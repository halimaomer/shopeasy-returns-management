# ------------------------------------------------------------------
# Sprint 4: Startet alles, was für die Workflow-Demo gebraucht wird.
#
# Aufruf (im Ordner des Repos, PowerShell):
#   .\camunda\start-demo.ps1
#   .\camunda\start-demo.ps1 -C8RunPfad "D:\Camunda\c8run-8.10.12"
#
# Voraussetzungen: Java 21, Docker Desktop (läuft), Camunda 8 Run entpackt.
# ------------------------------------------------------------------
param(
    [string]$C8RunPfad = "$env:USERPROFILE\Camunda\c8run\c8run-8.10.12"
)

$repo = Split-Path -Parent $PSScriptRoot
$logs = Join-Path $env:TEMP "shopeasy-logs"
New-Item -ItemType Directory -Force $logs | Out-Null

function Warte-Auf([string]$name, [string]$url, [int]$sekunden = 180) {
    Write-Host "Warte auf $name ..." -NoNewline
    for ($i = 0; $i -lt $sekunden; $i += 3) {
        try { Invoke-WebRequest $url -UseBasicParsing -TimeoutSec 3 | Out-Null; Write-Host " bereit"; return }
        catch { Start-Sleep 3; Write-Host "." -NoNewline }
    }
    Write-Host " NICHT erreichbar ($url)" -ForegroundColor Red
}

# 1) RabbitMQ (Message Broker) per Docker
Write-Host "1/5 RabbitMQ und Test-Postfach Mailpit starten (Docker)"
Push-Location $repo; docker compose up -d | Out-Null; Pop-Location

# 2) Camunda 8 Run (Workflow-Engine, Operate, Tasklist)
Write-Host "2/5 Camunda 8 Run starten"
try { Invoke-WebRequest "http://localhost:8080/v2/topology" -UseBasicParsing -TimeoutSec 3 | Out-Null; Write-Host "    läuft bereits" }
catch {
    Start-Process -FilePath (Join-Path $C8RunPfad "c8run.exe") -ArgumentList "start" -WorkingDirectory $C8RunPfad -WindowStyle Minimized
    Warte-Auf "Camunda" "http://localhost:8080/v2/topology"
}

# 3) Prozess, Entscheidungstabelle und Formulare in Camunda deployen
Write-Host "3/5 BPMN, DMN und Formulare deployen"
$dateien = @(Get-Item "$repo\camunda\bpmn\*.bpmn", "$repo\camunda\bpmn\*.dmn", "$repo\camunda\forms\*.form")
$curlArgs = @("-s", "-X", "POST", "http://localhost:8080/v2/deployments")
foreach ($d in $dateien) { $curlArgs += "-F"; $curlArgs += "resources=@$($d.FullName)" }
$antwort = & curl.exe @curlArgs
if ($antwort -match '"processDefinitionVersion":(\d+)') { Write-Host "    Prozess 'Retoure bearbeiten' Version $($Matches[1])" } else { Write-Host "    $antwort" }

# Kandidatengruppen für die User Tasks anlegen (sachbearbeitung, lager)
# und den Demo-Benutzer in beide Gruppen aufnehmen. Gibt es sie schon, passiert nichts.
foreach ($g in @(@("sachbearbeitung", "Sachbearbeitung"), @("lager", "Lager"))) {
    $body = '{"groupId":"' + $g[0] + '","name":"' + $g[1] + '"}'
    try { Invoke-RestMethod -Method Post "http://localhost:8080/v2/groups" -ContentType "application/json" -Body $body | Out-Null } catch { }
    try { Invoke-RestMethod -Method Put "http://localhost:8080/v2/groups/$($g[0])/users/demo" | Out-Null } catch { }
}
Write-Host "    Gruppen 'sachbearbeitung' und 'lager' bereit (Benutzer demo ist in beiden)"

# 4) Unsere Java-Programme in eigenen Fenstern
function Starte-Fenster([string]$titel, [string]$befehl, [string]$log) {
    $cmd = "`$host.UI.RawUI.WindowTitle='$titel'; Set-Location '$repo'; $befehl 2>&1 | Tee-Object -FilePath '$logs\$log'"
    Start-Process powershell -ArgumentList "-NoExit", "-Command", $cmd
}
Write-Host "4/5 Java-Programme starten (je ein Fenster)"
Push-Location $repo; .\mvnw.cmd -q -DskipTests compile; Pop-Location
Starte-Fenster "ShopEasy REST-API + Job Worker (Port 8081)" ".\mvnw.cmd spring-boot:run" "app.log"
Starte-Fenster "ShopEasy gRPC-Server (Port 9090)" ".\mvnw.cmd -q exec:java '-Dexec.mainClass=ArticleConditionServer'" "grpc.log"
Starte-Fenster "ShopEasy gRPC-Worker (Zustandsbewertung)" ".\mvnw.cmd -q exec:java '-Dexec.mainClass=ZustandsbewertungWorker'" "worker.log"
Warte-Auf "REST-API" "http://localhost:8081/returns"

# 5) Übersicht
Write-Host ""
Write-Host "5/5 Fertig. Wichtige Adressen:" -ForegroundColor Green
Write-Host "    Tasklist (Aufgaben):   http://localhost:8080/tasklist   (demo / demo)"
Write-Host "    Operate (Monitoring):  http://localhost:8080/operate    (demo / demo)"
Write-Host "    REST-API:              http://localhost:8081/returns"
Write-Host "    RabbitMQ:              http://localhost:15672           (shopeasy / shopeasy)"
Write-Host "    E-Mails (Mailpit):     http://localhost:8025"
Write-Host "    ERP (Simulation):      https://anhe0003.github.io/this-and-that/ERP_Bestandsbuchung.html"
Write-Host ""
Write-Host "Neue Retoure vom Marktplatz simulieren:"
Write-Host "    Invoke-RestMethod -Method Post http://localhost:8081/demo/szenario/standard"
Write-Host "    (weitere Szenarien: webshop, verdacht, frist, fristablauf)"
Write-Host ""
Write-Host "Kunden-Mail simulieren:"
Write-Host "    Invoke-RestMethod -Method Post http://localhost:8081/demo/mail"
Write-Host "Lager meldet Wareneingang (ID anpassen):"
Write-Host "    Invoke-RestMethod -Method Post http://localhost:8081/demo/ware-eingang/RET-DEMO-1234"
