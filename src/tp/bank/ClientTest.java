package tp.bank;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;

/**
 * Client de test. Chaque envoi est consigné dans historique.log (version du client des événements,
 * indépendante du journal du serveur) :
 *   horodatage;txId;source;destination;montant;réponse      (réponse = réponse du serveur ou TIMEOUT)
 *   horodatage;SOLDES;A=..;B=..
 *
 * Usage :
 *   java -cp out tp.bank.ClientTest envoyer TX001 A B 30
 *   java -cp out tp.bank.ClientTest soldes
 *   java -cp out tp.bank.ClientTest concurrence
 * Options : --port=7000  --historique=historique.log
 */
public class ClientTest {

    static final int CONNEXION_MS = 2000;
    static final int REPONSE_MS = 3000;
    private static final DateTimeFormatter HORODATAGE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");
    private static final Object VERROU_HISTORIQUE = new Object();

    static int port = Serveur.PORT_DEFAUT;
    static String historique = "historique.log";

    /** Résultat d'un échange : réponse reçue, ou raison de l'absence de réponse. */
    static final class Echange {
        boolean envoye = false;
        String reponse = null;
        String raison = null;
    }

    public static void main(String[] args) throws Exception {
        List<String> pos = new ArrayList<>();
        for (String a : args) {
            if (a.startsWith("--port=")) {
                port = Integer.parseInt(a.substring("--port=".length()));
            } else if (a.startsWith("--historique=")) {
                historique = a.substring("--historique=".length());
            } else {
                pos.add(a);
            }
        }
        if (pos.isEmpty()) {
            usage();
            return;
        }
        switch (pos.get(0)) {
            case "envoyer":
                if (pos.size() != 5) {
                    usage();
                    return;
                }
                for (String s : pos) {
                    if (s.isEmpty() || s.indexOf(';') >= 0 || s.matches(".*\\s.*")) {
                        System.err.println("Argument invalide : " + s);
                        System.exit(2);
                    }
                }
                System.exit(envoyer(pos.get(1), pos.get(2), pos.get(3), pos.get(4)) ? 0 : 1);
                return;
            case "soldes":
                System.exit(soldes() ? 0 : 1);
                return;
            case "concurrence":
                System.exit(concurrence() ? 0 : 1);
                return;
            default:
                usage();
        }
    }

    private static void usage() {
        System.err.println("Usage : ClientTest envoyer <txId> <source> <destination> <montant>");
        System.err.println("        ClientTest soldes");
        System.err.println("        ClientTest concurrence");
        System.err.println("Options : --port=7000 --historique=historique.log");
        System.exit(2);
    }

    /** Envoie un virement ; retourne true si une réponse a été reçue. Consigne dans l'historique. */
    static boolean envoyer(String txId, String source, String destination, String montant) {
        Echange e = echanger("VIREMENT;" + txId + ";" + source + ";" + destination + ";" + montant);
        String enregistre;
        if (e.reponse != null) {
            enregistre = e.reponse;
        } else if (!e.envoye) {
            enregistre = "ECHEC_CONNEXION"; // la demande n'est jamais partie
        } else {
            enregistre = "TIMEOUT";         // partie, mais aucune réponse : le client ne sait pas
        }
        ajouterHistorique(horodatage() + ";" + txId + ";" + source + ";" + destination + ";"
                + montant + ";" + enregistre);
        if (e.reponse != null) {
            System.out.println(e.reponse);
            return true;
        }
        System.out.println("AUCUNE REPONSE (" + e.raison + ")");
        return false;
    }

    static boolean soldes() {
        Echange e = echanger("SOLDES");
        if (e.reponse == null) {
            System.out.println("AUCUNE REPONSE (" + e.raison + ")");
            return false;
        }
        ajouterHistorique(horodatage() + ";" + e.reponse); // SOLDES;A=..;B=.. -> "ts;SOLDES;A=..;B=.."
        System.out.println(e.reponse);
        return true;
    }

    /**
     * 20 threads lancés en même temps : 18 virements distincts de 1 (A vers B) et 2 envois
     * identiques de TX001 (A vers B, 30). Les 2 envois de TX001 ne doivent débiter qu'une seule fois.
     */
    static boolean concurrence() throws InterruptedException {
        final int distincts = 18;
        final CountDownLatch depart = new CountDownLatch(1);
        final List<String> reponses = Collections.synchronizedList(new ArrayList<String>());
        List<Thread> threads = new ArrayList<>();

        for (int i = 1; i <= distincts; i++) {
            final String tx = String.format("TXC%02d", i);
            threads.add(lancer(depart, reponses, tx, "1"));
        }
        for (int i = 0; i < 2; i++) {
            threads.add(lancer(depart, reponses, "TX001", "30"));
        }
        depart.countDown(); // top départ simultané
        for (Thread t : threads) {
            t.join();
        }

        int ok = 0;
        int sansReponse = 0;
        for (String r : reponses) {
            if (r.startsWith("OK;")) {
                ok++;
            } else if (r.startsWith("AUCUNE")) {
                sansReponse++;
            }
        }
        System.out.println("Concurrence : " + threads.size() + " threads, " + ok + " OK, "
                + sansReponse + " sans reponse");
        boolean bon = soldes();
        return bon && sansReponse == 0 && ok == threads.size();
    }

    private static Thread lancer(final CountDownLatch depart, final List<String> reponses,
                                 final String tx, final String montant) {
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    depart.await();
                } catch (InterruptedException e) {
                    return;
                }
                Echange e = echanger("VIREMENT;" + tx + ";A;B;" + montant);
                String enregistre = e.reponse != null ? e.reponse : (e.envoye ? "TIMEOUT" : "ECHEC_CONNEXION");
                ajouterHistorique(horodatage() + ";" + tx + ";A;B;" + montant + ";" + enregistre);
                reponses.add(e.reponse != null ? e.reponse : "AUCUNE REPONSE");
            }
        });
        t.start();
        return t;
    }

    /** Une connexion, une demande, une réponse (avec délai maximal). */
    static Echange echanger(String requete) {
        Echange e = new Echange();
        try (Socket s = new Socket()) {
            s.connect(new InetSocketAddress("127.0.0.1", port), CONNEXION_MS);
            s.setSoTimeout(REPONSE_MS);
            OutputStream out = s.getOutputStream();
            out.write((requete + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            e.envoye = true;
            BufferedReader in = new BufferedReader(
                    new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            String ligne = in.readLine();
            if (ligne == null) {
                e.raison = "connexion coupee par le serveur";
            } else {
                e.reponse = ligne;
            }
        } catch (SocketTimeoutException ex) {
            e.raison = e.envoye ? "timeout" : "connexion impossible";
        } catch (IOException ex) {
            e.raison = e.envoye ? "connexion coupee par le serveur" : "connexion impossible";
        }
        return e;
    }

    private static String horodatage() {
        return LocalDateTime.now().format(HORODATAGE);
    }

    private static void ajouterHistorique(String ligne) {
        synchronized (VERROU_HISTORIQUE) {
            try {
                java.nio.file.Path p = Paths.get(historique).toAbsolutePath();
                if (p.getParent() != null) {
                    Files.createDirectories(p.getParent());
                }
                Files.write(p, (ligne + "\n").getBytes(StandardCharsets.UTF_8),
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException ex) {
                System.err.println("Impossible d'ecrire l'historique : " + ex.getMessage());
            }
        }
    }
}
