package tp.bank;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Contrôleur indépendant (l'"auditeur externe").
 *
 * Il N'UTILISE PAS la classe Banque : il relit uniquement les deux fichiers de traces
 *   - journal.log     (ce que le serveur a fait)
 *   - historique.log  (ce que le client a envoyé et reçu)
 * et recalcule tout lui-même à partir des soldes initiaux (A=100, B=50).
 *
 * Quatre vérifications :
 *   1. Unicité des débits   : chaque txId apparaît au plus une fois dans le journal.
 *   2. Rattachement         : chaque ligne du journal a une demande correspondante dans l'historique
 *                             (même txId, mêmes données) et chaque réponse du serveur de l'historique
 *                             correspond au journal.
 *   3. Soldes               : soldes recalculés == dernière ligne SOLDES de l'historique.
 *   4. Conservation du total: la somme recalculée (et la somme observée) vaut 150.
 *
 * Usage : java -cp out tp.bank.Controleur [journal.log] [historique.log]
 * Code de sortie : 0 si tout est OK, 1 sinon.
 */
public class Controleur {

    // Valeurs de référence, volontairement dupliquées : le contrôleur ne dépend pas du code du serveur.
    private static final int INITIAL_A = 100;
    private static final int INITIAL_B = 50;
    private static final int TOTAL_ATTENDU = INITIAL_A + INITIAL_B;

    /** Ligne du journal : numéro;horodatage;txId;source;destination;montant;résultat. */
    private static final class LigneJournal {
        final String txId;
        final String source;
        final String destination;
        final int montant;
        final String resultat;

        LigneJournal(String txId, String source, String destination, int montant, String resultat) {
            this.txId = txId;
            this.source = source;
            this.destination = destination;
            this.montant = montant;
            this.resultat = resultat;
        }

        boolean memesDonnees(String s, String d, int m) {
            return source.equals(s) && destination.equals(d) && montant == m;
        }
    }

    /** Demande de l'historique : horodatage;txId;source;destination;montant;réponse. */
    private static final class Demande {
        final String txId;
        final String source;
        final String destination;
        final String montantTexte;
        final String reponse; // réponse complète du serveur (ex. "OK;TX001") ou TIMEOUT...
        final String code;    // premier champ de la réponse (OK, REFUS_SOLDE, TIMEOUT, ...)

        Demande(String txId, String source, String destination, String montantTexte, String reponse) {
            this.txId = txId;
            this.source = source;
            this.destination = destination;
            this.montantTexte = montantTexte;
            this.reponse = reponse;
            this.code = reponse.split(";", 2)[0];
        }

        Integer montant() {
            try {
                return Integer.valueOf(montantTexte.trim());
            } catch (NumberFormatException e) {
                return null;
            }
        }
    }

    public static void main(String[] args) throws IOException {
        String cheminJournal = args.length > 0 ? args[0] : "journal.log";
        String cheminHisto = args.length > 1 ? args[1] : "historique.log";

        List<String> problemesLecture = new ArrayList<>();
        List<LigneJournal> journal = lireJournal(cheminJournal, problemesLecture);
        List<Demande> demandes = new ArrayList<>();
        List<int[]> observations = new ArrayList<>(); // dernière ligne SOLDES : {A, B}
        lireHistorique(cheminHisto, demandes, observations, problemesLecture);

        System.out.println("Controleur independant");
        System.out.println("  journal    : " + cheminJournal + " (" + journal.size() + " ligne(s))");
        System.out.println("  historique : " + cheminHisto + " (" + demandes.size() + " demande(s), "
                + observations.size() + " releve(s) de soldes)");
        System.out.println();

        boolean tout = true;
        tout &= afficher("1. Unicite des debits", verifierUnicite(journal));
        List<String> rattachement = verifierRattachement(journal, demandes);
        rattachement.addAll(0, problemesLecture);
        tout &= afficher("2. Rattachement journal <-> historique", rattachement);

        int[] recalcules = new int[2];
        List<String> pSoldes = verifierSoldes(journal, observations, recalcules);
        tout &= afficher("3. Soldes recalcules", pSoldes);
        tout &= afficher("4. Conservation du total (" + TOTAL_ATTENDU + ")",
                verifierTotal(recalcules, observations));

        System.out.println();
        System.out.println(tout ? "RESULTAT GLOBAL : OK" : "RESULTAT GLOBAL : ECHEC");
        System.exit(tout ? 0 : 1);
    }

    // ------------------------------------------------------------------ lecture des fichiers

    private static List<LigneJournal> lireJournal(String chemin, List<String> problemes) throws IOException {
        List<LigneJournal> res = new ArrayList<>();
        if (!Files.exists(Paths.get(chemin))) {
            problemes.add("journal introuvable : " + chemin);
            return res;
        }
        for (String l : Files.readAllLines(Paths.get(chemin), StandardCharsets.UTF_8)) {
            if (l.trim().isEmpty()) {
                continue;
            }
            String[] c = l.split(";", -1);
            if (c.length != 7) {
                problemes.add("ligne de journal illisible : " + l);
                continue;
            }
            try {
                res.add(new LigneJournal(c[2], c[3], c[4], Integer.parseInt(c[5]), c[6]));
            } catch (NumberFormatException e) {
                problemes.add("montant illisible dans le journal : " + l);
            }
        }
        return res;
    }

    private static void lireHistorique(String chemin, List<Demande> demandes, List<int[]> observations,
                                       List<String> problemes) throws IOException {
        if (!Files.exists(Paths.get(chemin))) {
            problemes.add("historique introuvable : " + chemin);
            return;
        }
        for (String l : Files.readAllLines(Paths.get(chemin), StandardCharsets.UTF_8)) {
            if (l.trim().isEmpty()) {
                continue;
            }
            String[] c = l.split(";", 6);
            if (c.length == 4 && c[1].equals("SOLDES")) {
                try {
                    observations.add(new int[]{parseSolde(c[2], "A"), parseSolde(c[3], "B")});
                } catch (RuntimeException e) {
                    problemes.add("releve de soldes illisible dans l'historique : " + l);
                }
            } else if (c.length == 6) {
                demandes.add(new Demande(c[1], c[2], c[3], c[4], c[5]));
            } else {
                problemes.add("ligne d'historique illisible : " + l);
            }
        }
    }

    private static int parseSolde(String champ, String compte) {
        if (!champ.startsWith(compte + "=")) {
            throw new IllegalArgumentException(champ);
        }
        return Integer.parseInt(champ.substring(compte.length() + 1));
    }

    // ------------------------------------------------------------------ vérifications

    /** 1. Chaque txId apparaît au plus une fois dans le journal. */
    private static List<String> verifierUnicite(List<LigneJournal> journal) {
        Map<String, Integer> compte = new LinkedHashMap<>();
        for (LigneJournal l : journal) {
            Integer n = compte.get(l.txId);
            compte.put(l.txId, n == null ? 1 : n + 1);
        }
        List<String> pb = new ArrayList<>();
        for (Map.Entry<String, Integer> e : compte.entrySet()) {
            if (e.getValue() > 1) {
                pb.add("txId " + e.getKey() + " present " + e.getValue() + " fois dans le journal");
            }
        }
        return pb;
    }

    /** 2. Rattachement dans les deux sens. */
    private static List<String> verifierRattachement(List<LigneJournal> journal, List<Demande> demandes) {
        List<String> pb = new ArrayList<>();

        // journal -> historique : chaque effet du journal vient d'une demande envoyée par le client
        for (LigneJournal l : journal) {
            boolean trouvee = false;
            for (Demande d : demandes) {
                Integer m = d.montant();
                if (d.txId.equals(l.txId) && m != null && l.memesDonnees(d.source, d.destination, m)) {
                    trouvee = true;
                    break;
                }
            }
            if (!trouvee) {
                pb.add("txId " + l.txId + " : ligne du journal sans demande correspondante dans l'historique");
            }
        }

        // historique -> journal : chaque réponse du serveur est justifiée par le journal
        for (Demande d : demandes) {
            if (!d.code.equals("OK") && !d.code.startsWith("REFUS_")) {
                continue; // TIMEOUT, ECHEC_CONNEXION, ERR;... : pas de réponse métier à vérifier
            }
            LigneJournal l = trouver(journal, d.txId);
            Integer m = d.montant();
            if (l == null) {
                pb.add("txId " + d.txId + " : reponse '" + d.reponse + "' sans ligne dans le journal");
                continue;
            }
            if (!d.reponse.equals(d.code + ";" + d.txId)) {
                pb.add("txId " + d.txId + " : reponse mal formee '" + d.reponse + "'");
            }
            boolean memes = m != null && l.memesDonnees(d.source, d.destination, m);
            if (d.code.equals("REFUS_CONFLIT")) {
                if (memes) {
                    pb.add("txId " + d.txId + " : REFUS_CONFLIT alors que les donnees sont identiques au journal");
                }
            } else {
                if (!memes) {
                    pb.add("txId " + d.txId + " : reponse " + d.code
                            + " alors que les donnees different du journal");
                } else if (!d.code.equals(l.resultat)) {
                    pb.add("txId " + d.txId + " : reponse " + d.code + " != resultat du journal " + l.resultat);
                }
            }
        }
        return pb;
    }

    private static LigneJournal trouver(List<LigneJournal> journal, String txId) {
        for (LigneJournal l : journal) {
            if (l.txId.equals(txId)) {
                return l;
            }
        }
        return null;
    }

    /** 3. Recalcul des soldes depuis les soldes initiaux et les lignes OK ; comparaison au dernier relevé. */
    private static List<String> verifierSoldes(List<LigneJournal> journal, List<int[]> observations,
                                               int[] sortie) {
        List<String> pb = new ArrayList<>();
        int a = INITIAL_A;
        int b = INITIAL_B;
        for (LigneJournal l : journal) {
            if (!l.resultat.equals("OK")) {
                continue;
            }
            boolean sAB = l.source.equals("A") && l.destination.equals("B");
            boolean sBA = l.source.equals("B") && l.destination.equals("A");
            if (l.montant <= 0 || !(sAB || sBA)) {
                pb.add("txId " + l.txId + " : ligne OK invalide (" + l.source + "->" + l.destination
                        + ", montant " + l.montant + ")");
                continue;
            }
            if (sAB) {
                a -= l.montant;
                b += l.montant;
            } else {
                b -= l.montant;
                a += l.montant;
            }
            if (a < 0 || b < 0) {
                pb.add("txId " + l.txId + " : solde negatif apres cette ligne (A=" + a + ", B=" + b + ")");
            }
        }
        sortie[0] = a;
        sortie[1] = b;
        if (observations.isEmpty()) {
            pb.add("aucune ligne SOLDES dans l'historique (lancer 'soldes' en dernier avant le controle)");
        } else {
            int[] dernier = observations.get(observations.size() - 1);
            if (dernier[0] != a || dernier[1] != b) {
                pb.add("recalcule A=" + a + " B=" + b + " mais dernier releve de l'historique A="
                        + dernier[0] + " B=" + dernier[1]);
            }
        }
        return pb;
    }

    /** 4. La somme des soldes (recalculée et observée) vaut toujours 150. */
    private static List<String> verifierTotal(int[] recalcules, List<int[]> observations) {
        List<String> pb = new ArrayList<>();
        int total = recalcules[0] + recalcules[1];
        if (total != TOTAL_ATTENDU) {
            pb.add("somme recalculee = " + total + " au lieu de " + TOTAL_ATTENDU);
        }
        for (int[] o : observations) {
            if (o[0] + o[1] != TOTAL_ATTENDU) {
                pb.add("releve observe A=" + o[0] + " B=" + o[1] + " : somme " + (o[0] + o[1])
                        + " au lieu de " + TOTAL_ATTENDU);
            }
        }
        return pb;
    }

    private static boolean afficher(String titre, List<String> problemes) {
        boolean ok = problemes.isEmpty();
        System.out.println("[" + (ok ? "OK    " : "ECHEC ") + "] " + titre);
        for (String p : problemes) {
            System.out.println("          - " + p);
        }
        return ok;
    }
}
