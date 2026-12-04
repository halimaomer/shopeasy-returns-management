# Sprint 4: Beendet die Java-Programme der Demo (REST-API, gRPC-Server, gRPC-Worker).
# Camunda 8 Run und RabbitMQ laufen weiter. Zum Beenden:
#   Camunda:  im c8run-Ordner  .\c8run.exe stop
#   RabbitMQ: im Repo-Ordner   docker compose down
Get-CimInstance Win32_Process |
    Where-Object { $_.CommandLine -match 'ArticleConditionServer|ZustandsbewertungWorker|spring-boot:run|ReturnsManagementApplication' } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue; Write-Host "gestoppt: $($_.Name) $($_.ProcessId)" }
