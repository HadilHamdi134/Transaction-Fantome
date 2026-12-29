package tp.bank;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;

/**
 * Auto-test de la banque, sans réseau (étapes 2, 4 et 8 du plan).
 * Usage : java -cp out tp.bank.TestBanque     (code de sortie 0 = tout est bon)
 */
public class TestBanque {

    private static int echecs = 0;

    private static void verifie(String nom, Object attendu, Object obtenu) {
        boolean ok = attendu.equals(obtenu);
        System.out.println((ok ? "[OK]    " : "[ECHEC] ") + nom
                + (ok ? "" : "  attendu=" + attendu + "  obtenu=" + obtenu));
        if (!ok) {
            echecs++;
        }
    }

    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("tp-bank-test").toFile();
        File fichier = new File(dir, "journal.log");
        Banque.Resultat r;

        Journal j = new Journal(fichier.getPath());
        Banque b = new Banque(j, Banque.Panne.AUCUNE);
        b.reprendre();

        // --- règles de base
        verifie("soldes initiaux", "SOLDES;A=100;B=50", b.soldes());
        r = b.traiter("TX001", "A", "B", 30);
        verifie("TX001 A->B 30 : OK", "OK", r.code);
        verifie("TX001 est nouvelle", true, r.nouvelle);
        verifie("soldes apres TX001", "SOLDES;A=70;B=80", b.soldes());

        // --- idempotence (relance identique)
        r = b.traiter("TX001", "A", "B", 30);
        verifie("relance identique : meme resultat OK", "OK", r.code);
        verifie("relance identique : pas nouvelle", false, r.nouvelle);
        verifie("relance identique : pas de 2e debit", "SOLDES;A=70;B=80", b.soldes());

        // --- conflit d'identifiant
        verifie("TX001 avec 35 : conflit", "REFUS_CONFLIT", b.traiter("TX001", "A", "B", 35).code);
        verifie("TX001 destination differente : conflit", "REFUS_CONFLIT", b.traiter("TX001", "A", "A", 30).code);
        verifie("TX001 source differente : conflit", "REFUS_CONFLIT", b.traiter("TX001", "B", "A", 30).code);
        verifie("soldes inchanges apres conflits", "SOLDES;A=70;B=80", b.soldes());

        // --- refus
        verifie("TX002 A->B 500 : solde insuffisant", "REFUS_SOLDE", b.traiter("TX002", "A", "B", 500).code);
        verifie("TX003 compte inconnu", "REFUS_COMPTE", b.traiter("TX003", "A", "Z", 5).code);
        verifie("TX004 montant 0", "REFUS_COMPTE", b.traiter("TX004", "A", "B", 0).code);
        verifie("TX005 montant negatif", "REFUS_COMPTE", b.traiter("TX005", "A", "B", -5).code);
        verifie("TX006 source = destination", "REFUS_COMPTE", b.traiter("TX006", "A", "A", 5).code);
        verifie("soldes inchanges apres refus", "SOLDES;A=70;B=80", b.soldes());
        verifie("un refus enregistre est rendu a la relance", "REFUS_SOLDE", b.traiter("TX002", "A", "B", 500).code);

        // --- reprise : une nouvelle Banque relit le journal
        j.fermer();
        Journal j2 = new Journal(fichier.getPath());
        Banque b2 = new Banque(j2, Banque.Panne.AUCUNE);
        b2.reprendre();
        verifie("reprise : soldes reconstruits", "SOLDES;A=70;B=80", b2.soldes());
        r = b2.traiter("TX001", "A", "B", 30);
        verifie("reprise : relance TX001 = OK", "OK", r.code);
        verifie("reprise : relance TX001 pas nouvelle", false, r.nouvelle);
        verifie("reprise : pas de 2e debit", "SOLDES;A=70;B=80", b2.soldes());
        verifie("reprise : conflit toujours detecte", "REFUS_CONFLIT", b2.traiter("TX001", "A", "B", 35).code);
        verifie("reprise : refus memorise", "REFUS_SOLDE", b2.traiter("TX002", "A", "B", 500).code);
        verifie("reprise : numerotation continue", true, b2.traiter("TX007", "A", "B", 1).nouvelle);
        verifie("journal : 7 lignes (TX001..TX006 + TX007)", 7, j2.lireToutes().size());

        // --- ligne tronquée par une panne en plein milieu de l'écriture
        j2.fermer();
        Files.write(fichier.toPath(), "99;2026-12-20T10:00:00;TXBAD;A;B;1".getBytes("UTF-8"),
                java.nio.file.StandardOpenOption.APPEND);
        Journal j3 = new Journal(fichier.getPath());
        Banque b3 = new Banque(j3, Banque.Panne.AUCUNE);
        b3.reprendre();
        verifie("ligne tronquee ignoree a la reprise", "SOLDES;A=69;B=81", b3.soldes());
        verifie("ligne tronquee : TX008 ecrite proprement", "OK", b3.traiter("TX008", "A", "B", 1).code);
        j3.fermer();

        // --- concurrence : 50 threads, tous sur A->B, + 10 envois du même txId
        File fichier2 = new File(dir, "journal2.log");
        final Banque bc = new Banque(new Journal(fichier2.getPath()), Banque.Panne.AUCUNE);
        bc.reprendre();
        final CountDownLatch depart = new CountDownLatch(1);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            final String tx = i < 50 ? "T" + i : "MEME";
            final int montant = i < 50 ? 1 : 10;
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        depart.await();
                        bc.traiter(tx, "A", "B", montant);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            });
            threads.add(t);
            t.start();
        }
        depart.countDown();
        for (Thread t : threads) {
            t.join();
        }
        verifie("concurrence : 50x1 + une seule fois 10 debites", "SOLDES;A=40;B=110", bc.soldes());

        System.out.println();
        System.out.println(echecs == 0 ? "TOUS LES TESTS PASSENT" : echecs + " TEST(S) EN ECHEC");
        System.exit(echecs == 0 ? 0 : 1);
    }
}
