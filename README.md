
# P3 – Transaction fantôme : fiabilité d'une mini-banque TCP

Sécurité Informatique 3LI – ESSTHS 2026/2027.

## 1. Sujet

Prolonger la mini-banque TCP du TP : un virement enregistré doit rester correct après un **arrêt brutal du serveur** et un **nouvel envoi** (relance) par le client. Le serveur conserve durablement l'effet et le résultat de chaque virement (une relance identique rend le résultat enregistré, sans second débit), refuse la réutilisation d'un identifiant avec d'autres données, et un **contrôleur indépendant** vérifie l'unicité des débits, les soldes et la conservation du total.

> Documentation détaillée (schéma, idée, explication de chaque étape et de chaque choix, réponses aux questions) : [DOCUMENTATION_TECHNIQUE.md](DOCUMENTATION_TECHNIQUE.md).

## 2. Installation

- **JDK 8 ou plus récent** (le code n'utilise rien de plus récent que Java 8). Vérifier : `javac -version`.
- Aucune dépendance externe. Tout se passe en local (`127.0.0.1`, port 7000).

Compilation, depuis la racine du projet :

```
mkdir out
javac -encoding UTF-8 -d out src/tp/bank/*.java
```

(Sous PowerShell : `New-Item -ItemType Directory -Force out` à la place de `mkdir out`.)

## 3. Commandes de lancement

Trois fenêtres de terminal, toutes ouvertes à la racine du projet :

| Rôle | Commande |
|---|---|
| Serveur | `java -cp out tp.bank.Serveur` |
| Client de test | `java -cp out tp.bank.ClientTest envoyer TX001 A B 30` · `java -cp out tp.bank.ClientTest soldes` · `java -cp out tp.bank.ClientTest concurrence` |
| Contrôleur | `java -cp out tp.bank.Controleur` |

Options :

- Serveur : `--port=7000`, `--journal=journal.log`, `--panne=avant-journal|apres-journal|apres-reponse`
- Client : `--port=7000`, `--historique=historique.log`
- Contrôleur : `java -cp out tp.bank.Controleur [journal.log] [historique.log]` (code de sortie 0 = tout OK, 1 = échec)

Fichiers produits dans le dossier courant : `journal.log` (écrit par le serveur) et `historique.log` (écrit par le client).

## 4. Reproduire la démonstration

### 4.1 En une commande (Windows / PowerShell)

```
powershell -ExecutionPolicy Bypass -File scripts\demo.ps1 -Cas officiel
```

Le script compile, lance serveur/client/contrôleur, **annonce le résultat attendu avant chaque commande**, compare avec l'observation et range les traces dans `logs/officiel/`. Autres cas : `inedit`, `avant-journal`, `apres-reponse`, `concurrence`, `truque`, `tous` (défaut).

### 4.2 À la main : le scénario officiel, commande par commande

Partir de zéro : supprimer `journal.log` et `historique.log`.

| # | Fenêtre | Commande | Résultat attendu |
|---|---|---|---|
| 1 | Serveur | `java -cp out tp.bank.Serveur --panne=apres-journal` | `En ecoute sur 7000` ; soldes A=100, B=50 |
| 2 | Client | `java -cp out tp.bank.ClientTest envoyer TX001 A B 30` | `AUCUNE REPONSE (...)` ; le serveur a disparu ; `journal.log` contient `...;TX001;A;B;30;OK` |
| 3 | Serveur | `java -cp out tp.bank.Serveur` (redémarrage normal = reprise) puis, côté client, `... ClientTest soldes` | `SOLDES;A=70;B=80` |
| 4 | Client | `java -cp out tp.bank.ClientTest envoyer TX001 A B 30` (relance identique) | `OK;TX001`, soldes toujours A=70, B=80 |
| 5 | Client | `java -cp out tp.bank.ClientTest envoyer TX001 A B 35` | `REFUS_CONFLIT;TX001`, soldes A=70, B=80 |
| 6 | Client | `java -cp out tp.bank.ClientTest soldes` | `SOLDES;A=70;B=80` (total 150) |
| 7 | Contrôleur | `java -cp out tp.bank.Controleur` | 4 × `OK`, `RESULTAT GLOBAL : OK` |

**Important :** lancer `soldes` en dernier avant le contrôleur (il compare ses soldes recalculés au dernier relevé de l'historique).

### 4.3 Exemple de test (cas inédit du sujet, identifiant `TX_ORION_927`)

1. `java -cp out tp.bank.Serveur --panne=apres-journal`
2. `java -cp out tp.bank.ClientTest envoyer TX_ORION_927 A B 30` → aucune réponse ; **après enregistrement** : soldes attendus **A=70, B=80** (virement exécuté mais non confirmé au client).
3. Redémarrer le serveur sans option, puis relancer `envoyer TX_ORION_927 A B 30` → `OK;TX_ORION_927` ; soldes attendus **A=70, B=80** (**pas** de second débit).
4. `envoyer TX_ORION_927 A B 35` → `REFUS_CONFLIT;TX_ORION_927`.
5. `java -cp out tp.bank.Controleur` → 4 × `OK`.

Variante « un autre virement arrive pendant la relance » : voir `-Cas inedit` (A=60, B=90 à la fin). Journaux obtenus : `logs/inedit/`.

### 4.4 Autres tests

- Auto-test sans réseau : `java -cp out tp.bank.TestBanque` (règles, idempotence, conflit, reprise, ligne tronquée, concurrence).
- Concurrence réseau : `java -cp out tp.bank.ClientTest concurrence` (20 threads simultanés : 18 virements distincts de 1 + 2 envois identiques de `TX001`) puis le contrôleur. Sur un serveur neuf : A=52, B=98.
- Contrôleur sur un journal truqué : `-Cas truque` (une ligne `TX001` dupliquée) → `ECHEC` aux vérifications 1 et 3 ; voir `logs/truque/`.

## 5. Protocole

Une ligne de texte par message, terminée par `\r\n`, UTF-8 (comme dans le TP). Comptes au départ : **A = 100, B = 50**.

| Demande | Réponses possibles |
|---|---|
| `VIREMENT;txId;source;destination;montant` | `OK;txId` · `REFUS_SOLDE;txId` · `REFUS_COMPTE;txId` · `REFUS_CONFLIT;txId` · `ERR;FORMAT` |
| `SOLDES` | `SOLDES;A=70;B=80` |

`REFUS_COMPTE` couvre : compte inconnu, source = destination, montant ≤ 0.

Journal serveur (une ligne par virement traité **pour la première fois**, refus compris) :
`numéro;horodatage;txId;source;destination;montant;résultat`, p. ex. `1;2026-12-20T10:15:03;TX001;A;B;30;OK`.

Historique client (une ligne par envoi, relances comprises) :
`horodatage;txId;source;destination;montant;réponse` (`réponse` = réponse du serveur, ou `TIMEOUT` s'il n'en est pas venu) et `horodatage;SOLDES;A=..;B=..`.

## 6. Règles du serveur, points d'arrêt et règle de reprise

Pour un `VIREMENT` (méthode `Banque.traiter`, entièrement `synchronized`) :

1. `txId` jamais vu → vérifier (comptes, montant > 0, solde) → **écrire dans le journal sur disque (`fsync`)** → mettre à jour les soldes en mémoire → répondre.
2. `txId` déjà vu avec exactement les mêmes données (relance) → renvoyer le résultat enregistré, sans toucher aux soldes.
3. `txId` déjà vu avec un autre montant, une autre source ou une autre destination → `REFUS_CONFLIT`, rien ne change.

### Points d'arrêt (`--panne=...`, arrêt brutal par `Runtime.halt`)

| Point | Où | État du virement | Ce que voit le client | Après la relance |
|---|---|---|---|---|
| `avant-journal` | après la vérification, avant l'écriture du journal | **non exécuté** | aucune réponse | traité comme un nouveau virement : `OK` |
| `apres-journal` (cas du sujet) | après journal + mémoire, avant la réponse | **exécuté, non confirmé** | aucune réponse | résultat enregistré rendu : `OK`, un seul débit |
| `apres-reponse` | après l'envoi de la réponse | exécuté et confirmé | `OK;txId` | résultat enregistré rendu, un seul débit |

### Règle de reprise

Au démarrage, le serveur repart des soldes initiaux (A=100, B=50), relit `journal.log` ligne par ligne, **rejoue chaque virement dont le résultat est `OK`** et reconstruit la table `txId → (données, résultat)` (refus compris, pour répondre à une relance). Une ligne de fin de fichier tronquée par la panne est ignorée. Le serveur est alors dans l'état exact où il était avant la panne.

## 7. Résultat à auditer (« le virement a échoué parce que le client n'a pas reçu de réponse »)

**Affirmation fausse.** L'absence de réponse prouve seulement que *le client ne sait pas* (il ne distingue pas « demande perdue », « serveur tombé avant d'agir » et « serveur tombé après avoir agi »). Preuves dans `logs/officiel/` et `logs/inedit/` :

- `journal.log` contient `TX001;A;B;30;OK` **avant** la relance (écrit sur disque avant la panne) ;
- `historique.log` montre `TX001;A;B;30;TIMEOUT` puis, après la relance, `TX001;A;B;30;OK;TX001` ;
- **avant la relance** : virement *exécuté mais non confirmé au client* (A=70, B=80) ; **après la relance** : *exécuté et confirmé*, avec un seul débit (A=70, B=80) ;
- le contrôleur rattache la ligne du journal à la demande de l'historique et vérifie les soldes finaux.

## 8. Contenu du dépôt

```
src/tp/bank/Banque.java      soldes, règles métier, mémoire des transactions, reprise, points d'arrêt
src/tp/bank/Journal.java     écriture durable (fsync) et relecture du journal
src/tp/bank/Serveur.java     serveur TCP (un thread par client, timeout, lecture bornée)
src/tp/bank/ClientTest.java  client de test : envoyer / soldes / concurrence + historique.log
src/tp/bank/Controleur.java  contrôleur indépendant (n'utilise pas Banque)
src/tp/bank/TestBanque.java  auto-test sans réseau
scripts/demo.ps1             démonstration automatique avec résultats annoncés avant lancement
logs/                        journaux d'exemple reproductibles (officiel, inedit, avant-journal, apres-reponse, concurrence, truque)
DOCUMENTATION_TECHNIQUE.md   documentation technique complète
GUIDE_ETAPES_ET_PLAN_DE_TEST.md   guide des étapes, plan de test et préparation du rendu
```

## 9. Aide extérieure (IA)

> À relire et confirmer par l'étudiante avant le rendu : le barème impose de déclarer toute aide extérieure.

- **Claude (Anthropic), assistant IA dans VS Code** : à partir de mon plan de réalisation et de l'énoncé du projet, il a rédigé la première version du code Java (`src/tp/bank/*.java`), le script `scripts/demo.ps1`, ce README et `DOCUMENTATION_TECHNIQUE.md`, et a exécuté les tests dont les traces sont dans `logs/`.
- Le plan de réalisation et l'énoncé viennent de l'enseignant et de mes notes ; les briques réseau reprennent le style du TP (`ServerSocket`, un thread par client, `setSoTimeout`, lecture ligne par ligne UTF-8, fin de ligne `\r\n`).

## 10. Limites connues

- L'arrêt brutal est simulé par `Runtime.halt` (mort immédiate du processus, sans nettoyage). La durabilité face à une vraie coupure de courant repose sur `FileOutputStream.getFD().sync()` ; elle n'a pas été testée sur un arrachage électrique réel.
- Comptes fixes A et B ; un seul fichier journal sans compactage ; un seul virement à la fois (verrou global, choix de simplicité et de sûreté).
- Côté client, « aucune réponse » regroupe timeout et connexion coupée par le serveur ; les deux sont consignés `TIMEOUT` dans l'historique.
# Transaction-Fantome
