package tp.bank;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;

/**
 * Journal durable du serveur (le "cahier de caisse").
 *
 * Une ligne par virement traité pour la première fois :
 *   numéro;horodatage;txId;source;destination;montant;résultat
 *
 * Durabilité : chaque ligne est écrite puis forcée sur le disque (fsync) AVANT
 * que la banque ne modifie sa mémoire ou ne réponde au client.
 */
public class Journal {

    private static final DateTimeFormatter HORODATAGE =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    private final File fichier;
    private final FileOutputStream sortie;

    public Journal(String chemin) throws IOException {
        this.fichier = new File(chemin).getAbsoluteFile();
        File parent = fichier.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }
        reparerFinDeFichier();
        // true = mode ajout : on n'efface jamais l'existant
        this.sortie = new FileOutputStream(fichier, true);
    }

    /**
     * Si une panne a coupé l'écriture au milieu d'une ligne, le fichier ne se termine pas par
     * un retour à la ligne : on le referme pour que la prochaine ligne ne soit pas collée à
     * la ligne tronquée (la ligne tronquée sera ignorée à la relecture).
     */
    private void reparerFinDeFichier() throws IOException {
        if (!fichier.exists() || fichier.length() == 0) {
            return;
        }
        int dernier;
        try (RandomAccessFile raf = new RandomAccessFile(fichier, "r")) {
            raf.seek(raf.length() - 1);
            dernier = raf.read();
        }
        if (dernier != '\n') {
            try (FileOutputStream fos = new FileOutputStream(fichier, true)) {
                fos.write('\n');
                fos.getFD().sync();
            }
        }
    }

    /** Ajoute une ligne et la force sur le disque. Ne retourne qu'une fois l'écriture durable. */
    public synchronized void ecrire(long numero, String txId, String source, String destination,
                                    int montant, String resultat) throws IOException {
        String ligne = numero + ";" + LocalDateTime.now().format(HORODATAGE) + ";" + txId + ";"
                + source + ";" + destination + ";" + montant + ";" + resultat + "\n";
        sortie.write(ligne.getBytes(StandardCharsets.UTF_8));
        sortie.flush();
        sortie.getFD().sync(); // force l'écriture réelle sur le disque (pas seulement le tampon de l'OS)
    }

    /** Relit toutes les lignes valides (7 champs). Les lignes illisibles sont signalées et ignorées. */
    public List<String[]> lireToutes() throws IOException {
        List<String[]> lignes = new ArrayList<>();
        if (!fichier.exists()) {
            return lignes;
        }
        for (String l : Files.readAllLines(fichier.toPath(), StandardCharsets.UTF_8)) {
            if (l.trim().isEmpty()) {
                continue;
            }
            String[] champs = l.split(";", -1);
            if (champs.length == 7) {
                lignes.add(champs);
            } else {
                System.out.println("[journal] ligne illisible ignoree : " + l);
            }
        }
        return lignes;
    }

    public synchronized void fermer() throws IOException {
        sortie.close();
    }
}
