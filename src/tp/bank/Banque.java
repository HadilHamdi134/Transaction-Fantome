package tp.bank;

import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * La banque : soldes en mémoire, règles du virement, mémoire des transactions déjà vues.
 *
 * Règles (méthode traiter, entièrement synchronized : un seul virement à la fois) :
 *  1. txId jamais vu            -> vérifier, ECRIRE DANS LE JOURNAL (disque), puis mémoire, puis réponse.
 *  2. txId vu, mêmes données    -> renvoyer le résultat enregistré, sans toucher aux soldes (idempotence).
 *  3. txId vu, données != (montant, source ou destination) -> REFUS_CONFLIT, rien ne change.
 */
public class Banque {

    /** Points d'arrêt (pannes simulées). */
    public enum Panne {
        AUCUNE("aucune"),
        AVANT_JOURNAL("avant-journal"),
        APRES_JOURNAL("apres-journal"),
        APRES_REPONSE("apres-reponse");

        public final String nom;

        Panne(String nom) {
            this.nom = nom;
        }

        public static Panne depuis(String texte) {
            for (Panne p : values()) {
                if (p.nom.equals(texte)) {
                    return p;
                }
            }
            throw new IllegalArgumentException("point d'arret inconnu : " + texte
                    + " (avant-journal | apres-journal | apres-reponse)");
        }
    }

    /** Ce que la banque sait d'une transaction déjà traitée. */
    private static final class Transaction {
        final String source;
        final String destination;
        final int montant;
        final String resultat;

        Transaction(String source, String destination, int montant, String resultat) {
            this.source = source;
            this.destination = destination;
            this.montant = montant;
            this.resultat = resultat;
        }

        boolean memesDonnees(String s, String d, int m) {
            return source.equals(s) && destination.equals(d) && montant == m;
        }
    }

    /** Résultat d'un traitement : le code, et s'il s'agit d'un virement traité pour la première fois. */
    public static final class Resultat {
        public final String code;
        public final boolean nouvelle;

        Resultat(String code, boolean nouvelle) {
            this.code = code;
            this.nouvelle = nouvelle;
        }
    }

    public static final int SOLDE_INITIAL_A = 100;
    public static final int SOLDE_INITIAL_B = 50;

    private final Journal journal;
    private final Panne panne;
    private final Map<String, Integer> soldes = new LinkedHashMap<>();
    private final Map<String, Transaction> vues = new HashMap<>();
    private long dernierNumero = 0;

    public Banque(Journal journal, Panne panne) {
        this.journal = journal;
        this.panne = panne;
        soldesInitiaux();
    }

    private void soldesInitiaux() {
        soldes.clear();
        soldes.put("A", SOLDE_INITIAL_A);
        soldes.put("B", SOLDE_INITIAL_B);
    }

    /**
     * Reprise après redémarrage : repartir des soldes initiaux, relire le journal,
     * rejouer chaque virement OK et reconstruire la table txId -> transaction.
     */
    public synchronized void reprendre() throws IOException {
        soldesInitiaux();
        vues.clear();
        dernierNumero = 0;
        int rejoues = 0;
        List<String[]> lignes = journal.lireToutes();
        for (String[] l : lignes) {
            long numero;
            int montant;
            try {
                numero = Long.parseLong(l[0]);
                montant = Integer.parseInt(l[5]);
            } catch (NumberFormatException e) {
                System.out.println("[reprise] ligne ignoree (nombre invalide) : " + String.join(";", l));
                continue;
            }
            String txId = l[2];
            String source = l[3];
            String destination = l[4];
            String resultat = l[6];
            if (vues.containsKey(txId)) {
                System.out.println("[reprise] txId en double ignore : " + txId);
                continue;
            }
            if ("OK".equals(resultat)) {
                if (!soldes.containsKey(source) || !soldes.containsKey(destination)) {
                    System.out.println("[reprise] ligne OK ignoree (compte inconnu) : " + txId);
                    continue;
                }
                appliquer(source, destination, montant);
                rejoues++;
            }
            vues.put(txId, new Transaction(source, destination, montant, resultat));
            dernierNumero = Math.max(dernierNumero, numero);
        }
        System.out.println("Reprise : " + lignes.size() + " ligne(s) de journal, " + rejoues
                + " virement(s) OK rejoue(s), " + soldes());
    }

    public synchronized Resultat traiter(String txId, String source, String destination, int montant)
            throws IOException {
        Transaction vue = vues.get(txId);
        if (vue != null) {
            if (vue.memesDonnees(source, destination, montant)) {
                return new Resultat(vue.resultat, false); // règle 2 : relance identique
            }
            return new Resultat("REFUS_CONFLIT", false);  // règle 3 : identifiant réutilisé
        }

        String resultat = verifier(source, destination, montant);

        if (panne == Panne.AVANT_JOURNAL) {
            arret("avant-journal");
        }

        // 1) disque d'abord (si l'écriture échoue : exception, rien n'a changé en mémoire)
        long numero = dernierNumero + 1;
        journal.ecrire(numero, txId, source, destination, montant, resultat);
        dernierNumero = numero;

        // 2) mémoire ensuite
        if ("OK".equals(resultat)) {
            appliquer(source, destination, montant);
        }
        vues.put(txId, new Transaction(source, destination, montant, resultat));

        if (panne == Panne.APRES_JOURNAL) {
            arret("apres-journal"); // virement durable, client sans réponse : le cas du sujet
        }

        // 3) la réponse est envoyée par l'appelant, en dernier
        return new Resultat(resultat, true);
    }

    private String verifier(String source, String destination, int montant) {
        if (!soldes.containsKey(source) || !soldes.containsKey(destination)
                || source.equals(destination) || montant <= 0) {
            return "REFUS_COMPTE";
        }
        if (soldes.get(source) < montant) {
            return "REFUS_SOLDE";
        }
        return "OK";
    }

    private void appliquer(String source, String destination, int montant) {
        soldes.put(source, soldes.get(source) - montant);
        soldes.put(destination, soldes.get(destination) + montant);
    }

    public synchronized String soldes() {
        StringBuilder sb = new StringBuilder("SOLDES");
        for (Map.Entry<String, Integer> e : soldes.entrySet()) {
            sb.append(';').append(e.getKey()).append('=').append(e.getValue());
        }
        return sb.toString();
    }

    /** Vraie panne : halt() arrête la JVM immédiatement, sans rien nettoyer (contrairement à exit). */
    static void arret(String point) {
        System.out.println("!!! PANNE SIMULEE au point d'arret : " + point);
        System.out.flush();
        Runtime.getRuntime().halt(1);
    }
}
