package tp.bank;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/**
 * Serveur TCP de la mini-banque (même style que HardenedServer du TP) :
 * un ServerSocket, un thread par client, timeout de lecture, lecture ligne par ligne en UTF-8,
 * taille de ligne bornée, fin de ligne \r\n.
 *
 * Usage : java -cp out tp.bank.Serveur [--port=7000] [--journal=journal.log]
 *                                      [--panne=avant-journal|apres-journal|apres-reponse]
 */
public class Serveur {

    static final int PORT_DEFAUT = 7000;
    static final int TIMEOUT_CLIENT_MS = 8000;
    static final int LIGNE_MAX = 256;

    private static final Pattern IDENTIFIANT = Pattern.compile("[A-Za-z0-9_-]{1,40}");
    private static final Pattern MONTANT = Pattern.compile("-?[0-9]{1,9}");

    /** Réponse + indication "s'arrêter brutalement juste après l'avoir envoyée". */
    private static final class Rep {
        final String texte;
        final boolean haltApres;

        Rep(String texte, boolean haltApres) {
            this.texte = texte;
            this.haltApres = haltApres;
        }
    }

    /** Ligne dépassant LIGNE_MAX octets : on répond ERR;FORMAT et on ferme (protection mémoire). */
    private static final class LigneTropLongue extends IOException {
        private static final long serialVersionUID = 1L;
    }

    private final Banque banque;
    private final int port;
    private final Banque.Panne panne;

    public Serveur(Banque banque, int port, Banque.Panne panne) {
        this.banque = banque;
        this.port = port;
        this.panne = panne;
    }

    public static void main(String[] args) throws IOException {
        int port = PORT_DEFAUT;
        String journal = "journal.log";
        Banque.Panne panne = Banque.Panne.AUCUNE;
        try {
            for (String a : args) {
                if (a.startsWith("--port=")) {
                    port = Integer.parseInt(a.substring("--port=".length()));
                } else if (a.startsWith("--journal=")) {
                    journal = a.substring("--journal=".length());
                } else if (a.startsWith("--panne=")) {
                    panne = Banque.Panne.depuis(a.substring("--panne=".length()));
                } else {
                    throw new IllegalArgumentException("argument inconnu : " + a);
                }
            }
        } catch (IllegalArgumentException e) {
            System.err.println("Erreur : " + e.getMessage());
            System.err.println("Usage : Serveur [--port=7000] [--journal=journal.log] "
                    + "[--panne=avant-journal|apres-journal|apres-reponse]");
            System.exit(2);
            return;
        }

        Journal j = new Journal(journal);
        Banque banque = new Banque(j, panne);
        banque.reprendre(); // reconstruit l'état depuis journal.log
        new Serveur(banque, port, panne).lancer();
    }

    public void lancer() throws IOException {
        ServerSocket ecoute = new ServerSocket();
        ecoute.setReuseAddress(true);
        // Uniquement la boucle locale : la banque n'est pas exposée au réseau.
        ecoute.bind(new InetSocketAddress("127.0.0.1", port));
        System.out.println("En ecoute sur " + port + " (panne simulee : " + panne.nom + ")");
        while (true) {
            final Socket client = ecoute.accept();
            new Thread(new Runnable() {
                @Override
                public void run() {
                    servir(client);
                }
            }).start(); // un thread par client
        }
    }

    private void servir(Socket socket) {
        try (Socket s = socket) {
            s.setSoTimeout(TIMEOUT_CLIENT_MS); // un client lent ne bloque pas le serveur
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();
            while (true) {
                String ligne;
                try {
                    ligne = lireLigne(in);
                } catch (LigneTropLongue tropLongue) {
                    ecrire(out, "ERR;FORMAT");
                    return;
                }
                if (ligne == null) {
                    return; // le client a fermé
                }
                Rep rep = traiterLigne(ligne);
                System.out.println("[req] " + ligne + "  ->  " + rep.texte);
                ecrire(out, rep.texte);
                if (rep.haltApres) {
                    // Laisse partir la réponse, puis coupe le courant : panne après réponse.
                    try {
                        Thread.sleep(300);
                    } catch (InterruptedException ignore) {
                        Thread.currentThread().interrupt();
                    }
                    Banque.arret("apres-reponse");
                }
            }
        } catch (SocketTimeoutException e) {
            System.out.println("[timeout] client inactif, connexion fermee");
        } catch (IOException e) {
            System.out.println("[erreur reseau] " + e.getMessage());
        }
    }

    private Rep traiterLigne(String ligne) {
        String[] p = ligne.split(";", -1);
        if (p.length == 1 && p[0].equals("SOLDES")) {
            return new Rep(banque.soldes(), false);
        }
        if (p.length == 5 && p[0].equals("VIREMENT")
                && IDENTIFIANT.matcher(p[1]).matches() && !p[1].equals("SOLDES")
                && IDENTIFIANT.matcher(p[2]).matches()
                && IDENTIFIANT.matcher(p[3]).matches()
                && MONTANT.matcher(p[4]).matches()) {
            try {
                Banque.Resultat r = banque.traiter(p[1], p[2], p[3], Integer.parseInt(p[4]));
                return new Rep(r.code + ";" + p[1], panne == Banque.Panne.APRES_REPONSE && r.nouvelle);
            } catch (IOException e) {
                System.out.println("[erreur journal] " + e.getMessage());
                return new Rep("ERR;INTERNE", false);
            }
        }
        return new Rep("ERR;FORMAT", false);
    }

    /** Lit une ligne (jusqu'à \n, \r final retiré) en UTF-8, avec une taille maximale. */
    static String lireLigne(InputStream in) throws IOException {
        ByteArrayOutputStream tampon = new ByteArrayOutputStream();
        int octet;
        while ((octet = in.read()) != -1) {
            if (octet == '\n') {
                byte[] b = tampon.toByteArray();
                int n = b.length;
                if (n > 0 && b[n - 1] == '\r') {
                    n--;
                }
                return new String(b, 0, n, StandardCharsets.UTF_8);
            }
            tampon.write(octet);
            if (tampon.size() > LIGNE_MAX) {
                throw new LigneTropLongue();
            }
        }
        return null; // fin de flux (ligne incomplète éventuelle ignorée)
    }

    private static void ecrire(OutputStream out, String texte) throws IOException {
        out.write((texte + "\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
}
