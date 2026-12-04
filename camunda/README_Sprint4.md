# Sprint 4 – Workflow mit Camunda

Team 3: Selma & Halima

In Sprint 4 haben wir unseren Soll-Prozess aus Sprint 1 als **ausführbaren Workflow** in Camunda 8 umgesetzt und die Services aus Sprint 2 angebunden.

## Inhalt dieses Ordners

| Datei / Ordner | Inhalt |
| --- | --- |
| `bpmn/Retoure_bearbeiten.bpmn` | Ausführbarer Prozess „Retoure bearbeiten“ (BPMN 2.0, Camunda 8) |
| `bpmn/Zulaessigkeit.dmn` | Entscheidungstabelle „Zulässigkeit prüfen“ (DMN) |
| `forms/*.form` | 8 Formulare (Masken) für die menschlichen Aufgaben in der Tasklist |
| `docs/Systemarchitektur.png / .svg / .drawio` | Systemarchitektur (Aufgabe 1) |
| `docs/Retoure_bearbeiten.png` | Bild des ausführbaren Prozesses |
| `start-demo.ps1` / `stop-demo.ps1` | Startet/stoppt alles für die Vorführung |

Der Java-Code für die Anbindung liegt im normalen Projekt:

| Klasse | Aufgabe |
| --- | --- |
| `workflow/CamundaConfig` | Verbindung zur Workflow-Engine (CamundaClient) |
| `workflow/RetourenJobWorker` | Job Worker für REST und RabbitMQ (7 Job-Typen) |
| `workflow/JobFehlerbehandlung` | Gemeinsame Fehlerbehandlung: Retries mit wachsendem Abstand, danach Incident |
| `workflow/RetourenPoller` | Eingangskanal REST: holt neue Retouren (Status NEW) ab und meldet sie Camunda als Nachricht `retourenmeldung` |
| `workflow/WareneingangListener` | Hört auf die RabbitMQ-Nachricht RECEIVED vom Lager und meldet Camunda „Ware eingegangen“ |
| `workflow/DemoController`, `DemoSzenarien` | Testdaten für die Vorführung (neue Marktplatz-/Webshop-Retoure, eingehende Mail, Wareneingang im Lager) |
| `ZustandsbewertungWorker` (Standard-Package) | Job Worker für den gRPC-Service (Zustandsbewertung) |
| `messaging/CustomerNotificationMessage` | Nachricht „Kunde benachrichtigen“ für RabbitMQ |

---

## 1. Systemarchitektur

![Systemarchitektur](docs/Systemarchitektur.png)

Unsere Architektur entspricht dem Muster **„Services + Prozesssteuerung“** aus der Vorlesung (Integrationsstile, Folie 68):

- **Prozesssteuerung (Middleware):** Camunda 8 Run mit der Workflow-Engine **Zeebe**. Sie kennt den BPMN-Prozess und entscheidet, welcher Schritt als Nächstes dran ist.
- **Adapter (A):** Die **Job Worker**. Sie holen sich Aufgaben (Jobs) von Camunda ab, rufen den passenden Service auf und melden das Ergebnis zurück. Das ist das einzige wirklich neue Programm in Sprint 4.
- **Services (S):** unsere drei Komponenten aus Sprint 2 (REST-API, gRPC-Service, RabbitMQ).
- **Benutzerintegration:** Menschliche Schritte landen als Aufgabe mit Formular in der **Tasklist**. Mit **Operate** überwachen wir die laufenden Prozesse und beheben Fehler (Incidents).
- **ERP (Simulation):** die Webseite vom Dozenten, in die ein Mensch die Bestandsbuchung einträgt (wird in Sprint 5 per RPA automatisiert).

### Welcher Integrationsstil wo – und warum

| Verbindung | Integrationsstil | Kopplung | Begründung |
| --- | --- | --- | --- |
| Worker → REST-API | Entfernter Aufruf (RESTful), synchron | zeitlich eng | Retourendaten werden sofort gebraucht; Statusänderungen müssen bestätigt sein, bevor der Prozess weitergeht |
| Worker → gRPC-Service | Entfernter Aufruf (gRPC, Protocol Buffers als IDL), synchron | zeitlich eng | Das Gateway „Zustand neuwertig?“ braucht die Antwort ACCEPT / REJECT / MANUAL_REVIEW sofort |
| Worker → RabbitMQ | Nachrichtenaustausch, asynchron, Publish-Subscribe (Topic) | lose | Kundenbenachrichtigungen sind Geschäftsereignisse (Event Notification), keine Antwort nötig, mehrere Empfänger möglich |
| Poller → REST-API | Pull / Polling | lose | Marktplatz-Retouren werden regelmäßig abgeholt |
| Lager (RabbitMQ) → Camunda | Publish-Subscribe: die Nachricht `RECEIVED` wird an Camunda weitergegeben (Correlation Key = Retouren-ID) | lose | Der Prozess wartet am Event-Gateway „Rücksendung abwarten“, bis das Lager den Eingang meldet |
| Worker → Camunda | Job Worker holen Arbeit aktiv ab (Pull) | lose | Camunda muss die Services nicht kennen; Worker können ausfallen und später weitermachen |

Weil REST und gRPC zeitlich eng gekoppelt sind („The network is reliable“ ist ein Irrtum – Fallacies of Distributed Computing), haben wir eine **Fehlerbehandlung** eingebaut (siehe Abschnitt 3).

---

## 2. Ausführbarer Prozess

![Prozess](docs/Retoure_bearbeiten.png)

### Was gleich geblieben ist und was wir ergänzt haben

**Grundlage ist unser Soll-Prozess aus Sprint 1, unverändert:** Alle Pools (Kunde, ShopEasy, Retouren-Reporting), Bahnen, Schritte, Gateways und Namen sind übernommen, z. B. „Retourengrund klassifizieren“, das Event-Gateway „Rücksendung abwarten“ mit „Ware eingegangen“ / „Frist von 14 Tagen abgelaufen“, „Wareneingang im WMS scannen“, „Warenzustand dokumentieren“ und „Zustand neuwertig?“.

Laut Vorlesung (BPM, Folie 41) braucht ein ausführbarer Workflow mehr Details als das fachliche Modell. **Technische Details** (ändern das Bild nicht):

1. **Nur der ShopEasy-Pool ist ausführbar.** Die Pools **Kunde** und **Retouren-Reporting** bleiben im Modell, sind aber als nicht ausführbar markiert (`isExecutable=false`). Der Kunde ist ein externer Teilnehmer, das Reporting wird erst später umgesetzt.
2. **Service Tasks, Send Tasks und Nachrichten-Ereignisse** haben einen **Job-Typ** (z. B. `grund-klassifizieren`). Daran erkennt der passende Job Worker, dass er zuständig ist. Jeder Job hat `retries="3"`.
3. **User Tasks** haben ein **Formular** (Camunda Forms) – das sind die „Masken“ aus der Aufgabenstellung. Außerdem hat jeder User Task eine **Zuweisung** (Assignment → Candidate groups) passend zu seiner Bahn: `sachbearbeitung` oder `lager`. Nur Mitglieder dieser Gruppe sollen die Aufgabe übernehmen; feste Personen (Assignee) tragen wir bewusst nicht ein, damit jede Kollegin aus der Gruppe die Aufgabe ziehen kann. Die beiden Gruppen legt das Startskript in Camunda an (Benutzer `demo` ist für die Vorführung in beiden).
4. **Gateways** haben echte **Bedingungen** in FEEL, z. B. `decision = "ACCEPT" and missbrauchsrisiko != "HOCH"`.
5. „Zulässigkeit prüfen“ ist eine **DMN-Entscheidungstabelle** (Business Rule Task).
6. Das Startereignis „Anmeldung eingegangen“ ist ein **Nachrichten-Startereignis** (`retourenmeldung`). „Ware eingegangen“ wartet auf die Nachricht `ware-eingegangen` mit der Retouren-ID als **Correlation Key**.
7. **Send Task und Nachrichten an den Kunden laufen über den Camunda E-Mail-Connector** (Job-Typ `io.camunda:email:1`, SMTP). Betreff und Text sind FEEL-Ausdrücke mit der Retouren-ID, Empfänger ist die Kunden-E-Mail. Zusätzlich hängt an diesen Elementen ein **Execution Listener** (Start) mit unserem Job Worker: Er schickt weiterhin die Benachrichtigung über RabbitMQ bzw. setzt bei „Retoure abgelehnt“ den Status REJECTED. Für die Demo nimmt ein lokales Test-Postfach (**Mailpit**, http://localhost:8025) die Mails an, es geht nichts nach draußen.

**Drei Ergänzungen im Bild**, die die Aufgabenstellung verlangt:

| Ergänzung | Warum |
| --- | --- |
| Gateway **„Eingangskanal?“** + User Task **„Retoure aus Mail erfassen“** | Testfall „Retourenmeldung per Mail“. Das Auslesen der Mail ist in Sprint 4 noch manuell. REST (Marktplatz und Webshop) geht direkt weiter. |
| Service Task **„Warenzustand bewerten (gRPC)“** + Fehler-Grenzereignis **„Service nicht erreichbar“** | Einbindung des gRPC-Service aus Sprint 2 und Testfall „Service nicht erreichbar“ |
| **„Bestand im ERP aktualisieren“** in die Bahn Sachbearbeitung verschoben | Die ERP-Buchung macht in Sprint 4 noch ein Mensch im ERP-Webfrontend (Sprint 5: RPA) |

Außerdem ist **„Missbrauchsrisiko prüfen (KI)“** vorerst ein User Task: Die KI kommt erst in Sprint 5, bis dahin entscheidet ein Mensch.

### Ablauf

| Schritt | Typ | Wer / was | Service |
| --- | --- | --- | --- |
| Anmeldung eingegangen | Nachrichten-Start | Poller (REST) oder eingehende Mail | Camunda-Nachricht `retourenmeldung` |
| Eingangskanal? | Gateway | `kanal = "MAIL"` → Mail erfassen, sonst REST (Marktplatz / Webshop) | – |
| Retoure aus Mail erfassen | User Task | Sachbearbeitung (Formular mit Mailtext) | – |
| Anmeldung zentral erfassen | Service Task | `anmeldung-erfassen`: Mail-Retoure anlegen bzw. REST-Daten abrufen | REST POST `/returns`, GET `/returns/{id}`, `/orders/{id}` |
| Retourengrund klassifizieren | Service Task | `grund-klassifizieren`: PASSFORM / QUALITAETSMANGEL / FEHLER_SHOPEASY / KUNDENWUNSCH | – |
| Zulässigkeit prüfen | Business Rule Task | DMN-Tabelle | – |
| Prüfergebnis? | Gateway | zulässig / verdacht / unzulässig | – |
| Verdachtsfall manuell prüfen | User Task | Sachbearbeitung | – |
| Retoure abgelehnt | Nachrichten-Endereignis | E-Mail-Connector (Ablehnungs-Mail); Listener `ablehnung-senden` (REJECTED + Nachricht) | E-Mail (SMTP), REST PATCH, RabbitMQ |
| Retourenlabel erstellen | Service Task | `label-erstellen` (APPROVED → LABEL_CREATED) | REST PATCH |
| Label automatisch versenden | Send Task | E-Mail-Connector (Mail mit Label-Link an den Kunden); Listener `kunde-benachrichtigen` (LABEL_CREATED) | E-Mail (SMTP), RabbitMQ |
| Rücksendung abwarten | Event-Gateway | wartet auf „Ware eingegangen“ **oder** Timer 14 Tage | – |
| Ware eingegangen | Nachrichten-Zwischenereignis | Lager meldet RECEIVED über RabbitMQ → `WareneingangListener` | RabbitMQ → Camunda |
| Retoure wegen Fristablauf schließen | Service Task | `status-aktualisieren` (CANCELLED), danach „Retoure abgebrochen“ (E-Mail-Connector + Listener `kunde-benachrichtigen`) | REST PATCH, E-Mail (SMTP), RabbitMQ |
| Status-Update an Kunden | Nachrichten-Zwischenereignis | E-Mail-Connector; Listener `kunde-benachrichtigen` (RECEIVED) | E-Mail (SMTP), RabbitMQ |
| Wareneingang im WMS scannen | User Task | Gruppe `lager` | – |
| Warenzustand dokumentieren | User Task | Gruppe `lager` | – |
| Missbrauchsrisiko prüfen (KI) | User Task | Gruppe `lager` (**KI-Aktivität, vorerst manuell**) | – |
| Warenzustand bewerten (gRPC) | Service Task | `zustand-bewerten` (RECEIVED → INSPECTED, dann gRPC) | gRPC `CheckCondition` |
| Zustand neuwertig? | Gateway | ja = ACCEPT und Risiko nicht HOCH, sonst nein | – |
| Annahme/Ablehnung entscheiden | User Task | Gruppe `sachbearbeitung` | – |
| Rückversand/Entsorgung/Spende veranlassen | User Task | Gruppe `sachbearbeitung` | – |
| Bestand im ERP aktualisieren | User Task | Gruppe `sachbearbeitung`, **manuell im ERP-Webfrontend** | – |
| Rückerstattung bzw. Gutschein auslösen | Service Task | `erstattung-ausloesen` (ACCEPTED → REFUNDED) | REST PATCH |
| Erstattung bestätigt | Nachrichten-Endereignis | E-Mail-Connector; Listener `kunde-benachrichtigen` (REFUNDED) | E-Mail (SMTP), RabbitMQ |

### Regeln (DMN „Zulässigkeit prüfen“, Hit Policy FIRST)

| Tage seit Lieferung | Warenwert | Menge | Ergebnis | Begründung |
| --- | --- | --- | --- | --- |
| > 30 | – | – | UNZULAESSIG | Rückgabefrist überschritten |
| – | > 300 € | – | VERDACHT | hoher Warenwert, Missbrauchsgefahr |
| – | – | > 3 | VERDACHT | ungewöhnlich viele Artikel |
| – | – | – | ZULAESSIG | sonst |

### Statusmodell aus Sprint 2 im Prozess

Die Job Worker setzen den Status der Retoure über die REST-API. Dabei gelten die Statusregeln aus Sprint 2:

```
NEW -> APPROVED -> LABEL_CREATED -> RECEIVED -> INSPECTED -> ACCEPTED -> REFUNDED
                                                  |-> MANUAL_REVIEW -> ACCEPTED / REJECTED
NEW -> REJECTED (unzulässig)          LABEL_CREATED -> CANCELLED (Frist abgelaufen)
```

---

## 3. Fehlerbehandlung

| Fehler | Verhalten | Wo sieht man es? |
| --- | --- | --- |
| REST-API nicht erreichbar oder Fehler (z. B. 404) | Job wird **3-mal** wiederholt (5 s, 10 s, 15 s Abstand). Danach entsteht ein **Incident**. Nach der Behebung klickt man in Operate auf „Retry“. | Operate (rotes Symbol) |
| gRPC-Service nicht erreichbar | 3 Wiederholungen, danach **BPMN-Fehler `SERVICE_NICHT_ERREICHBAR`**. Das Fehler-Grenzereignis leitet zu „Annahme/Ablehnung entscheiden“. Der Prozess bleibt **nicht hängen**, ein Mensch entscheidet. | Tasklist, Operate |
| Ware kommt nicht an | Am Event-Gateway „Rücksendung abwarten“ gewinnt der Timer (14 Tage): Retoure wird auf CANCELLED gesetzt und der Kunde informiert | Operate |
| Doppelte Ausführung eines Jobs (z. B. nach Fehler) | Worker sind **idempotent**: Ist ein Status schon gesetzt oder eine Retoure schon angelegt, wird der Schritt übersprungen (vgl. Vorlesung „Idempotent Receiver“) | Log |
| Ungültige Status-Nachricht in RabbitMQ | wie in Sprint 2: Dead-Letter-Queue | RabbitMQ-Oberfläche |

**Warum zwei verschiedene Strategien?** Ein REST-Fehler ist technisch (z. B. Server neu starten) – dann soll ein Administrator ihn beheben und den Schritt wiederholen (Incident). Beim gRPC-Service gibt es eine **fachliche Alternative**: Ein Mensch kann den Zustand selbst bewerten. Deshalb wird dort der Fehler im Prozess modelliert.

---

## 4. Testfälle (Demonstration)

Alle Testfälle wurden am 30.11.2026 lokal mit dem Prozess nach unserem Soll-Modell durchgespielt. Ergebnis jeweils am Status der Retoure in der REST-API und am Prozessende in Operate geprüft.

Bei allen Fällen mit Rücksendung meldet das Lager den Eingang mit `POST /demo/ware-eingang/{returnId}` (schickt RECEIVED über RabbitMQ, wie in Sprint 2).

| # | Testfall | So startet man ihn | Erwartetes Ergebnis | Ergebnis |
| --- | --- | --- | --- | --- |
| 1 | Retourenmeldung vom **REST-Service**, angenommen | `POST /demo/szenario/standard`, Wareneingang melden, im Lager „Neuwertig“, Risiko niedrig | Klassifizierung PASSFORM, gRPC ACCEPT → ERP buchen → REFUNDED | ✅ REFUNDED, „Erstattung bestätigt“ |
| 2 | Retourenmeldung per **E-Mail**, abgelehnt | `POST /demo/mail`, in der Tasklist „Retoure aus Mail erfassen“ ausfüllen (Grund Defekt), im Lager „Beschädigt“ + Foto, Entscheidung „nein“ | Retoure wird per REST angelegt, QUALITAETSMANGEL, gRPC REJECT → Rückversand | ✅ REJECTED, „Retoure abgelehnt“ |
| 3 | **Manuelle Überprüfung** (Retoure aus dem **Webshop**) | `POST /demo/szenario/webshop`, im Lager „Leichte Gebrauchsspuren“, Entscheidung „ja“ | REST-Weg wie Marktplatz, gRPC MANUAL_REVIEW → manuell angenommen → REFUNDED | ✅ REFUNDED |
| 4 | Verdachtsfall (Regel), abgelehnt | `POST /demo/szenario/verdacht` (449 €), Freigabe „nein“ | DMN = VERDACHT → abgelehnt | ✅ REJECTED |
| 5 | Unzulässig (Frist) | `POST /demo/szenario/frist` (45 Tage) | DMN = UNZULAESSIG → automatisch abgelehnt | ✅ REJECTED |
| 6 | Ware kommt nicht an | `POST /demo/szenario/fristablauf` (Frist 1 Minute statt 14 Tage) | Timer am Event-Gateway → CANCELLED | ✅ CANCELLED nach 1 min, „Retoure abgebrochen“ |
| 7 | **Service nicht erreichbar** (gRPC) | gRPC-Server-Fenster schließen, dann `standard` durchspielen | 3 Retries → BPMN-Fehler → manuelle Entscheidung | ✅ decision = KEINE, manuell angenommen → REFUNDED |
| 8 | **Service-Fehler** (REST) → Incident | Retourenmeldung mit nicht existierender Retouren-ID (Befehl unten) | 3 Retries → Incident in Operate | ✅ Incident `JOB_NO_RETRIES` (404) an „Anmeldung zentral erfassen“ |

Testfall 8 starten (PowerShell):
```powershell
Invoke-RestMethod -Method Post http://localhost:8080/v2/messages/publication -ContentType 'application/json' -Body '{"name":"retourenmeldung","correlationKey":"RET-GIBT-ES-NICHT","variables":{"kanal":"REST","returnId":"RET-GIBT-ES-NICHT"}}'
```

---

## 5. Demo starten

Voraussetzungen: Java 21, Docker Desktop (läuft), Camunda 8 Run (Download: https://github.com/camunda/camunda/releases, Datei `camunda8-run-8.10.12-windows-x86_64.zip`, entpacken nach `%USERPROFILE%\Camunda\c8run`).

```powershell
.\camunda\start-demo.ps1
```

Das Skript
1. startet RabbitMQ (Docker),
2. startet Camunda 8 Run (falls es noch nicht läuft),
3. deployt Prozess, DMN und Formulare,
4. startet drei Fenster: REST-API + Job Worker (Port 8081), gRPC-Server (9090), gRPC-Worker.

| Oberfläche | Adresse | Login |
| --- | --- | --- |
| Tasklist | http://localhost:8080/tasklist | demo / demo |
| Operate | http://localhost:8080/operate | demo / demo |
| REST-API | http://localhost:8081/returns | – |
| RabbitMQ | http://localhost:15672 | shopeasy / shopeasy |
| E-Mails an Kunden (Mailpit) | http://localhost:8025 | – |
| ERP (Simulation) | https://anhe0003.github.io/this-and-that/ERP_Bestandsbuchung.html | – |

Neue Marktplatz-Retoure simulieren (der Poller startet den Prozess nach höchstens 15 Sekunden):
```powershell
Invoke-RestMethod -Method Post http://localhost:8081/demo/szenario/standard
```
Weitere Szenarien: `webshop`, `verdacht`, `frist`, `fristablauf`.

Eingehende Kunden-Mail simulieren (startet den Prozess, die Aufgabe „Retoure aus Mail erfassen“ erscheint in der Tasklist):
```powershell
Invoke-RestMethod -Method Post http://localhost:8081/demo/mail
```

Lager meldet „Paket ist angekommen“ (Retouren-ID anpassen):
```powershell
Invoke-RestMethod -Method Post http://localhost:8081/demo/ware-eingang/RET-DEMO-1234
```

Beenden: `.\camunda\stop-demo.ps1` (beendet die Java-Programme).

**Webshop:** Anmeldungen im eigenen Webshop landen technisch genauso in der Retouren-REST-API wie Marktplatz-Retouren (Marketplace = WEBSHOP). Deshalb nehmen sie im Prozess denselben REST-Weg; ein eigener dritter Pfad ist auf ShopEasy-Seite nicht nötig.

**Hinweis Port:** Die REST-API läuft ab Sprint 4 auf **Port 8081**, weil Camunda 8 Run Port 8080 belegt.

---

## 6. KI-Nutzung in Sprint 4
