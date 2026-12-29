<#
.SYNOPSIS
  Rejoue les scénarios du projet P3 "Transaction fantôme" de bout en bout (serveur + client + contrôleur).

.DESCRIPTION
  Pour chaque commande, le script ANNONCE le résultat attendu AVANT de lancer, puis compare.
  Les journaux produits sont rangés dans logs/<cas>/ (journal.log, historique.log, controleur.txt, serveur-*.txt).

.PARAMETER Cas
  officiel      scénario officiel (étape 11) : TX001, panne après journal, reprise, relance, conflit
  inedit        cas inédit du sujet : TX_ORION_927, panne après journal, relance + autre virement simultanés
  avant-journal panne AVANT l'écriture du journal
  apres-reponse panne APRES l'envoi de la réponse
  concurrence   20 threads simultanés (18 virements distincts + 2 envois identiques de TX001)
  truque        contrôleur sur un journal volontairement truqué (TX001 dupliqué) : doit échouer
  tous          tous les cas ci-dessus (défaut)

.EXAMPLE
  powershell -ExecutionPolicy Bypass -File scripts\demo.ps1 -Cas officiel
#>
param(
    [ValidateSet("officiel", "inedit", "avant-journal", "apres-reponse", "concurrence", "truque", "tous")]
    [string]$Cas = "tous"
)

$ErrorActionPreference = "Stop"
$racine = Split-Path -Parent $PSScriptRoot
Set-Location $racine
[Environment]::CurrentDirectory = $racine   # pour que les processus lancés partent de la racine du projet

$script:echecs = 0
$script:serveur = $null

# ----------------------------------------------------------------------------- outils Java
function Trouver-Outil([string]$nom) {
    $cmd = Get-Command $nom -ErrorAction SilentlyContinue
    if ($cmd) { return $cmd.Source }
    if ($env:JAVA_HOME) {
        $p = Join-Path $env:JAVA_HOME "bin\$nom.exe"
        if (Test-Path $p) { return $p }
    }
    $c = Get-ChildItem "C:\Program Files\Java\jdk*\bin\$nom.exe", "C:\Program Files\Eclipse Adoptium\jdk*\bin\$nom.exe" `
        -ErrorAction SilentlyContinue | Select-Object -First 1
    if ($c) { return $c.FullName }
    throw "$nom introuvable : installer un JDK (8 ou plus) ou definir JAVA_HOME."
}
$javac = Trouver-Outil "javac"
$java = Trouver-Outil "java"

function Compiler {
    New-Item -ItemType Directory -Force out | Out-Null
    $sources = (Get-ChildItem src -Recurse -Filter *.java).FullName
    & $javac -encoding UTF-8 -d out $sources
    if ($LASTEXITCODE -ne 0) { throw "Compilation en echec" }
}

# ----------------------------------------------------------------------------- serveur
function Attendre-Port([int]$port = 7000) {
    for ($i = 0; $i -lt 60; $i++) {
        try {
            $c = New-Object Net.Sockets.TcpClient
            $c.Connect("127.0.0.1", $port)
            $c.Close()
            return
        } catch { Start-Sleep -Milliseconds 200 }
    }
    throw "Le serveur n'ecoute pas sur le port $port"
}

function Port-Libre([int]$port = 7000) {
    try {
        $c = New-Object Net.Sockets.TcpClient
        $c.Connect("127.0.0.1", $port)
        $c.Close()
        throw "Le port $port est deja utilise : arreter l'autre serveur d'abord."
    } catch [System.Net.Sockets.SocketException] { }
}

function Demarrer-Serveur([string]$dir, [string]$panne, [string]$nomLog) {
    $a = @("-cp", "out", "tp.bank.Serveur", "--journal=$dir/journal.log")
    if ($panne) { $a += "--panne=$panne" }
    $script:serveur = Start-Process -FilePath $java -ArgumentList $a -WorkingDirectory $racine `
        -PassThru -NoNewWindow -RedirectStandardOutput "$dir/$nomLog" -RedirectStandardError "$dir/$nomLog.err"
    Attendre-Port
}

function Arreter-Serveur {
    if ($script:serveur -and -not $script:serveur.HasExited) {
        # /T : tue tout l'arbre (le java du PATH est un lanceur qui demarre le vrai java en processus enfant)
        & taskkill /PID $script:serveur.Id /T /F | Out-Null
        $script:serveur.WaitForExit(5000) | Out-Null
    }
    $script:serveur = $null
}

function Attendre-Arret-Serveur([int]$secondes = 5) {
    $script:serveur.WaitForExit($secondes * 1000) | Out-Null
    return $script:serveur.HasExited
}

# ----------------------------------------------------------------------------- vérifications
function Annoncer([string]$titre, [string]$attendu) {
    Write-Host ""
    Write-Host ">> $titre" -ForegroundColor Cyan
    Write-Host "   ATTENDU : $attendu" -ForegroundColor Yellow
}

function Constater([bool]$ok, [string]$observe) {
    if ($ok) { Write-Host "   OBSERVE : $observe  -> CONFORME" -ForegroundColor Green }
    else { Write-Host "   OBSERVE : $observe  -> NON CONFORME" -ForegroundColor Red; $script:echecs++ }
}

function Client([string]$dir, [string[]]$arguments) {
    $sortie = & $java -cp out tp.bank.ClientTest @arguments "--historique=$dir/historique.log" | Out-String
    return $sortie.Trim()
}

function Controle([string]$dir) {
    $sortie = & $java -cp out tp.bank.Controleur "$dir/journal.log" "$dir/historique.log" | Out-String
    $code = $LASTEXITCODE
    Set-Content -Path "$dir/controleur.txt" -Value $sortie -Encoding ascii
    Write-Host $sortie
    return $code
}

function Nouveau-Dossier([string]$nom) {
    $dir = "logs/$nom"
    if (Test-Path $dir) { Remove-Item -Recurse -Force $dir }
    New-Item -ItemType Directory -Force $dir | Out-Null
    return $dir
}

function Journal-Contient([string]$dir, [string]$motif) {
    $f = "$dir/journal.log"
    return (Test-Path $f) -and ((Get-Content $f -Raw) -match $motif)
}

# ----------------------------------------------------------------------------- scénarios
function Cas-Officiel {
    Write-Host "`n===== SCENARIO OFFICIEL (etape 11) =====" -ForegroundColor White
    $d = Nouveau-Dossier "officiel"
    Port-Libre
    Demarrer-Serveur $d "apres-journal" "serveur-1-panne.txt"

    Annoncer "Moment 1 : serveur lance avec --panne=apres-journal, avant tout virement" "SOLDES;A=100;B=50"
    $r = Client $d @("soldes"); Constater ($r -eq "SOLDES;A=100;B=50") $r

    Annoncer "Moment 2 : envoyer TX001 A B 30" "aucune reponse cote client, serveur arrete, journal contient TX001 OK"
    $r = Client $d @("envoyer", "TX001", "A", "B", "30")
    $mort = Attendre-Arret-Serveur
    Constater ($r -like "AUCUNE REPONSE*" -and $mort -and (Journal-Contient $d "TX001;A;B;30;OK")) `
        "client='$r' ; serveur arrete=$mort ; journal contient TX001 OK=$(Journal-Contient $d 'TX001;A;B;30;OK')"

    Annoncer "Moment 3 : relancer le serveur normalement (reprise), puis soldes" "SOLDES;A=70;B=80"
    Demarrer-Serveur $d "" "serveur-2-reprise.txt"
    $r = Client $d @("soldes"); Constater ($r -eq "SOLDES;A=70;B=80") $r

    Annoncer "Moment 4 : relance identique TX001 A B 30" "OK;TX001 et soldes inchanges A=70 B=80 (pas de 2e debit)"
    $r = Client $d @("envoyer", "TX001", "A", "B", "30")
    $s = Client $d @("soldes")
    Constater ($r -eq "OK;TX001" -and $s -eq "SOLDES;A=70;B=80") "$r puis $s"

    Annoncer "Moment 5 : TX001 A B 35 (meme identifiant, autre montant)" "REFUS_CONFLIT;TX001, soldes A=70 B=80"
    $r = Client $d @("envoyer", "TX001", "A", "B", "35")
    $s = Client $d @("soldes")
    Constater ($r -eq "REFUS_CONFLIT;TX001" -and $s -eq "SOLDES;A=70;B=80") "$r puis $s"

    Annoncer "Moment 6 : solde insuffisant, TX002 A B 500" "REFUS_SOLDE;TX002"
    $r = Client $d @("envoyer", "TX002", "A", "B", "500"); Constater ($r -eq "REFUS_SOLDE;TX002") $r

    Annoncer "Moment 7 : soldes finaux (le total vaut 150)" "SOLDES;A=70;B=80"
    $r = Client $d @("soldes"); Constater ($r -eq "SOLDES;A=70;B=80") $r

    Arreter-Serveur
    Annoncer "Controleur independant" "4 verifications OK"
    Constater ((Controle $d) -eq 0) "code de sortie du controleur"
}

function Cas-Inedit {
    Write-Host "`n===== CAS INEDIT (diapo 19-20) : TX_ORION_927 =====" -ForegroundColor White
    $d = Nouveau-Dossier "inedit"
    Port-Libre
    Demarrer-Serveur $d "apres-journal" "serveur-1-panne.txt"

    Annoncer "Envoyer TX_ORION_927 A B 30 : le serveur s'arrete apres le journal, avant la reponse" `
        "aucune reponse, journal contient TX_ORION_927 OK"
    $r = Client $d @("envoyer", "TX_ORION_927", "A", "B", "30")
    $mort = Attendre-Arret-Serveur
    Constater ($r -like "AUCUNE REPONSE*" -and $mort -and (Journal-Contient $d "TX_ORION_927;A;B;30;OK")) `
        "client='$r' ; serveur arrete=$mort"

    Annoncer "Redemarrage : soldes apres ENREGISTREMENT (virement execute mais non confirme au client)" "SOLDES;A=70;B=80"
    Demarrer-Serveur $d "" "serveur-2-reprise.txt"
    $r = Client $d @("soldes"); Constater ($r -eq "SOLDES;A=70;B=80") $r

    Annoncer "Relance de TX_ORION_927 pendant qu'un AUTRE virement arrive (TX_ORION_930 A B 10), en simultane" `
        "OK;TX_ORION_927 et OK;TX_ORION_930"
    $p1 = Start-Process -FilePath $java -WorkingDirectory $racine -PassThru -NoNewWindow `
        -ArgumentList @("-cp", "out", "tp.bank.ClientTest", "envoyer", "TX_ORION_927", "A", "B", "30", "--historique=$d/historique.log") `
        -RedirectStandardOutput "$d/client-relance.txt"
    $p2 = Start-Process -FilePath $java -WorkingDirectory $racine -PassThru -NoNewWindow `
        -ArgumentList @("-cp", "out", "tp.bank.ClientTest", "envoyer", "TX_ORION_930", "A", "B", "10", "--historique=$d/historique.log") `
        -RedirectStandardOutput "$d/client-autre.txt"
    $p1.WaitForExit(); $p2.WaitForExit()
    $r1 = (Get-Content "$d/client-relance.txt" -Raw).Trim(); $r2 = (Get-Content "$d/client-autre.txt" -Raw).Trim()
    Constater ($r1 -eq "OK;TX_ORION_927" -and $r2 -eq "OK;TX_ORION_930") "$r1 et $r2"

    Annoncer "Soldes apres la relance (un seul debit de 30, plus 10 pour l'autre virement)" `
        "SOLDES;A=60;B=90  (100-30-10 ; un second debit de la relance donnerait A=30 B=120 : ce serait un bug. Le brouillon de la diapo 20, A=40 B=110 apres relance, est faux)"
    $r = Client $d @("soldes"); Constater ($r -eq "SOLDES;A=60;B=90") $r

    Annoncer "TX_ORION_927 avec 35" "REFUS_CONFLIT;TX_ORION_927"
    $r = Client $d @("envoyer", "TX_ORION_927", "A", "B", "35"); Constater ($r -eq "REFUS_CONFLIT;TX_ORION_927") $r
    $s = Client $d @("soldes"); Constater ($s -eq "SOLDES;A=60;B=90") "soldes inchanges : $s"

    Arreter-Serveur
    Annoncer "Controleur independant" "4 verifications OK"
    Constater ((Controle $d) -eq 0) "code de sortie du controleur"
}

function Cas-AvantJournal {
    Write-Host "`n===== PANNE AVANT-JOURNAL =====" -ForegroundColor White
    $d = Nouveau-Dossier "avant-journal"
    Port-Libre
    Demarrer-Serveur $d "avant-journal" "serveur-1-panne.txt"
    Annoncer "TX010 A B 10 : panne AVANT l'ecriture du journal" "aucune reponse ET aucune ligne TX010 dans le journal"
    $r = Client $d @("envoyer", "TX010", "A", "B", "10")
    $mort = Attendre-Arret-Serveur
    Constater ($r -like "AUCUNE REPONSE*" -and $mort -and -not (Journal-Contient $d "TX010")) "client='$r' ; journal sans TX010"

    Demarrer-Serveur $d "" "serveur-2-reprise.txt"
    Annoncer "Apres redemarrage : rien n'a ete enregistre" "SOLDES;A=100;B=50"
    $r = Client $d @("soldes"); Constater ($r -eq "SOLDES;A=100;B=50") $r
    Annoncer "Relance de TX010 : traitee comme un NOUVEAU virement" "OK;TX010 puis SOLDES;A=90;B=60"
    $r = Client $d @("envoyer", "TX010", "A", "B", "10"); $s = Client $d @("soldes")
    Constater ($r -eq "OK;TX010" -and $s -eq "SOLDES;A=90;B=60") "$r puis $s"
    Arreter-Serveur
    Constater ((Controle $d) -eq 0) "controleur"
}

function Cas-ApresReponse {
    Write-Host "`n===== PANNE APRES-REPONSE =====" -ForegroundColor White
    $d = Nouveau-Dossier "apres-reponse"
    Port-Libre
    Demarrer-Serveur $d "apres-reponse" "serveur-1-panne.txt"
    Annoncer "TX020 A B 10 : le client RECOIT la reponse, puis le serveur tombe" "OK;TX020 puis serveur arrete"
    $r = Client $d @("envoyer", "TX020", "A", "B", "10")
    $mort = Attendre-Arret-Serveur
    Constater ($r -eq "OK;TX020" -and $mort) "client='$r' ; serveur arrete=$mort"

    Demarrer-Serveur $d "" "serveur-2-reprise.txt"
    Annoncer "Apres redemarrage : tout etait deja enregistre" "SOLDES;A=90;B=60"
    $r = Client $d @("soldes"); Constater ($r -eq "SOLDES;A=90;B=60") $r
    Annoncer "Relance de TX020 : meme reponse, pas de 2e debit" "OK;TX020 puis SOLDES;A=90;B=60"
    $r = Client $d @("envoyer", "TX020", "A", "B", "10"); $s = Client $d @("soldes")
    Constater ($r -eq "OK;TX020" -and $s -eq "SOLDES;A=90;B=60") "$r puis $s"
    Arreter-Serveur
    Constater ((Controle $d) -eq 0) "controleur"
}

function Cas-Concurrence {
    Write-Host "`n===== TEST DE CONCURRENCE =====" -ForegroundColor White
    $d = Nouveau-Dossier "concurrence"
    Port-Libre
    Demarrer-Serveur $d "" "serveur.txt"
    Annoncer "20 threads simultanes : 18 virements distincts de 1 (A->B) + 2 envois identiques de TX001 (30)" `
        "20 OK ; un seul debit de 30 : A = 100-18-30 = 52, B = 50+18+30 = 98, total 150"
    $r = Client $d @("concurrence")
    Write-Host $r
    Constater ($r -match "20 OK" -and $r -match "SOLDES;A=52;B=98") "voir ci-dessus"
    Arreter-Serveur
    Annoncer "Controleur independant (aucun txId en double, total 150)" "4 verifications OK"
    Constater ((Controle $d) -eq 0) "code de sortie du controleur"
}

function Cas-Truque {
    Write-Host "`n===== JOURNAL TRUQUE (TX001 duplique) =====" -ForegroundColor White
    if (-not (Test-Path "logs/officiel/journal.log")) { Cas-Officiel }
    $d = Nouveau-Dossier "truque"
    Copy-Item "logs/officiel/historique.log" "$d/historique.log"
    $lignes = Get-Content "logs/officiel/journal.log"
    $tx001 = $lignes | Where-Object { $_ -match ";TX001;" } | Select-Object -First 1
    # on insere une copie de la ligne TX001 juste apres l'originale : "debit" supplementaire de 30
    $nouveau = foreach ($l in $lignes) { $l; if ($l -eq $tx001) { $l } }
    Set-Content -Path "$d/journal.log" -Value $nouveau -Encoding ascii
    Annoncer "Controleur sur le journal truque" "ECHEC (verif. 1 txId en double ; verif. 3 soldes A=40 B=110 != releve A=70 B=80), code de sortie 1"
    $code = Controle $d
    Constater ($code -eq 1) "code de sortie du controleur = $code"
}

# ----------------------------------------------------------------------------- main
try {
    Compiler
    switch ($Cas) {
        "officiel" { Cas-Officiel }
        "inedit" { Cas-Inedit }
        "avant-journal" { Cas-AvantJournal }
        "apres-reponse" { Cas-ApresReponse }
        "concurrence" { Cas-Concurrence }
        "truque" { Cas-Truque }
        "tous" {
            Cas-Officiel; Cas-Inedit; Cas-AvantJournal; Cas-ApresReponse; Cas-Concurrence; Cas-Truque
        }
    }
}
finally {
    Arreter-Serveur
    # supprime les fichiers .err vides (stderr des serveurs)
    Get-ChildItem logs -Recurse -Filter *.err -ErrorAction SilentlyContinue | Where-Object { $_.Length -eq 0 } | Remove-Item -Force -ErrorAction SilentlyContinue
}

Write-Host ""
if ($script:echecs -eq 0) {
    Write-Host "=== TOUS LES RESULTATS SONT CONFORMES A L'ATTENDU ===" -ForegroundColor Green
    exit 0
}
Write-Host "=== $($script:echecs) RESULTAT(S) NON CONFORME(S) ===" -ForegroundColor Red
exit 1


