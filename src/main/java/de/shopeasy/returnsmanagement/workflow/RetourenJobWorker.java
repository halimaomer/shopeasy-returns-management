package de.shopeasy.returnsmanagement.workflow;

import de.shopeasy.returnsmanagement.client.ReturnApiClient;
import de.shopeasy.returnsmanagement.messaging.CustomerNotificationMessage;
import de.shopeasy.returnsmanagement.messaging.RabbitMqConfig;
import de.shopeasy.returnsmanagement.model.Customer;
import de.shopeasy.returnsmanagement.model.Order;
import de.shopeasy.returnsmanagement.model.ReturnItem;
import de.shopeasy.returnsmanagement.model.ReturnRequest;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.response.ActivatedJob;
import io.camunda.client.api.worker.JobClient;
import io.camunda.client.api.worker.JobHandler;
import io.camunda.client.api.worker.JobWorker;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

// Sprint 4: Job Worker = "Adapter" zwischen der Workflow-Engine und unseren Services.
//
// Ablauf für jeden Service Task im BPMN:
//   1. Der Worker fragt Camunda: "Gibt es Jobs vom Typ X?" (Polling über die Camunda-API)
//   2. Er liest die Prozessvariablen (z. B. returnId)
//   3. Er ruft den passenden Service auf (hier: unsere REST-API bzw. RabbitMQ)
//   4. Er meldet das Ergebnis zurück ("complete") oder einen Fehler ("fail")
//
// Die Job-Typen müssen genau so heißen wie im BPMN (zeebe:taskDefinition type="...").
//
// Der Zustands-Worker (gRPC) liegt NICHT hier, sondern im Standard-Package
// (ZustandsbewertungWorker.java), weil die vorgegebene .proto-Datei kein Java-Package hat.
@Component
@ConditionalOnProperty(name = "shopeasy.camunda.workers-enabled", havingValue = "true", matchIfMissing = true)
public class RetourenJobWorker {

    private static final Logger log = LoggerFactory.getLogger(RetourenJobWorker.class);

    private final CamundaClient camunda;
    private final ReturnApiClient api;
    private final RabbitTemplate rabbitTemplate;
    private final List<JobWorker> worker = new ArrayList<>();

    public RetourenJobWorker(CamundaClient camunda, ReturnApiClient api, RabbitTemplate rabbitTemplate) {
        this.camunda = camunda;
        this.api = api;
        this.rabbitTemplate = rabbitTemplate;
    }

    // Erst starten, wenn die REST-API selbst bereit ist (die Worker rufen sie über HTTP auf)
    @EventListener(ApplicationReadyEvent.class)
    public void starteWorker() {
        oeffne("anmeldung-erfassen", this::anmeldungErfassen);
        oeffne("grund-klassifizieren", this::grundKlassifizieren);
        oeffne("ablehnung-senden", this::ablehnungSenden);
        oeffne("label-erstellen", this::labelErstellen);
        oeffne("status-aktualisieren", this::statusAktualisieren);
        oeffne("erstattung-ausloesen", this::erstattungAusloesen);
        oeffne("kunde-benachrichtigen", this::kundeBenachrichtigen);
        log.info("Camunda Job Worker gestartet: {}", worker.size());
    }

    @PreDestroy
    public void stoppeWorker() {
        worker.forEach(JobWorker::close);
    }

    // Registriert einen Worker für einen Job-Typ. Technische Fehler gehen an die
    // gemeinsame Fehlerbehandlung (Retries -> Incident).
    private void oeffne(String jobTyp, JobHandler logik) {
        JobHandler mitFehlerbehandlung = (client, job) -> {
            try {
                logik.handle(client, job);
            } catch (Exception fehler) {
                JobFehlerbehandlung.technischerFehler(client, job, fehler);
            }
        };

        worker.add(camunda.newWorker()
                .jobType(jobTyp)
                .handler(mitFehlerbehandlung)
                .name("shopeasy-" + jobTyp)
                .timeout(Duration.ofSeconds(30))
                .open());
    }

    // -------------------------------------------------------------------
    // Job "anmeldung-erfassen" (Soll-Prozess: "Anmeldung zentral erfassen")
    //  - E-Mail: die abgetippte Retoure wird per REST POST /returns angelegt
    //  - danach (alle Kanäle): Retourendaten per REST GET /returns/{id} und
    //    /orders/{id} holen -> Daten für "Retourengrund klassifizieren" und die DMN-Regel
    // -------------------------------------------------------------------
    private void anmeldungErfassen(JobClient client, ActivatedJob job) {
        boolean perMail = "MAIL".equalsIgnoreCase(text(job, "kanal"));
        if (perMail) {
            legeMailRetoureAn(job);
        }
        Map<String, Object> variablen = holeRetourendaten(job, !perMail);
        variablen.put("kanal", perMail ? "MAIL" : "REST");
        abschliessen(client, job, variablen);
    }

    // -------------------------------------------------------------------
    // Job "grund-klassifizieren" (Soll-Prozess: "Retourengrund klassifizieren")
    // Ordnet den Retourengrund einer Kategorie zu. Die Kategorie wird in den
    // Formularen angezeigt und kann später fürs Reporting ausgewertet werden.
    // -------------------------------------------------------------------
    private void grundKlassifizieren(JobClient client, ActivatedJob job) {
        String grund = String.valueOf(text(job, "reason")).toUpperCase(Locale.ROOT);
        String kategorie = switch (grund) {
            case "SIZE_TOO_SMALL", "SIZE_TOO_LARGE" -> "PASSFORM";
            case "DEFECTIVE" -> "QUALITAETSMANGEL";
            case "WRONG_ITEM", "NOT_AS_DESCRIBED" -> "FEHLER_SHOPEASY";
            case "CHANGED_MIND" -> "KUNDENWUNSCH";
            default -> "SONSTIGES";
        };
        log.info("Retourengrund {} -> Kategorie {}", grund, kategorie);
        abschliessen(client, job, Map.of("grundKategorie", kategorie));
    }

    // -------------------------------------------------------------------
    // Job "ablehnung-senden" an den Endereignissen "Retoure abgelehnt"
    // (Nachrichten-Endereignis im Soll-Prozess): Status REJECTED per REST setzen
    // und die Ablehnung als Ereignis an RabbitMQ (Kundenbenachrichtigung) senden.
    // -------------------------------------------------------------------
    private void ablehnungSenden(JobClient client, ActivatedJob job) {
        setzeStatusFolge(text(job, "returnId"), "REJECTED");
        sendeBenachrichtigung(job, "REJECTED");
        abschliessen(client, job, Map.of());
    }

    // Retourendaten + Bestelldaten per REST holen
    private Map<String, Object> holeRetourendaten(ActivatedJob job, boolean fristAusBestellung) {
        String returnId = text(job, "returnId");

        ReturnRequest retoure = api.getReturnById(returnId);

        Map<String, Object> variablen = new HashMap<>(artikelVariablen(retoure.items()));
        variablen.put("orderId", retoure.orderId());
        variablen.put("marketplace", retoure.marketplace());
        variablen.put("reason", retoure.reason());
        variablen.put("reasonText", retoure.reasonText());
        variablen.put("customerEmail", retoure.customer() == null ? "" : retoure.customer().email());

        // Tage zwischen Bestellung und Retourenanmeldung (für die Rückgabefrist).
        // Bei E-Mail-Retouren hat die Sachbearbeitung den Wert schon im Formular erfasst.
        if (fristAusBestellung) {
            long tage = 0;
            try {
                Order bestellung = api.getOrderById(retoure.orderId());
                tage = Duration.between(bestellung.orderedAt(), retoure.requestedAt()).toDays();
            } catch (HttpClientErrorException.NotFound keineBestellung) {
                log.warn("Bestellung {} nicht gefunden, Frist wird mit 0 Tagen gerechnet", retoure.orderId());
            }
            variablen.put("tageSeitLieferung", tage);
        }
        return variablen;
    }

    // Per E-Mail gemeldete Retoure über REST POST /returns anlegen.
    // Danach ist sie wie eine Marktplatz-Retoure im System.
    private void legeMailRetoureAn(ActivatedJob job) {
        String returnId = text(job, "returnId");
        int menge = zahl(job, "menge").intValue();
        BigDecimal warenwert = BigDecimal.valueOf(zahl(job, "warenwert").doubleValue());
        BigDecimal stueckpreis = menge > 0
                ? warenwert.divide(BigDecimal.valueOf(menge), 2, RoundingMode.HALF_UP)
                : warenwert;

        ReturnRequest neu = new ReturnRequest(
                returnId,
                text(job, "orderId"),
                "EMAIL",
                "NEW",
                text(job, "reason"),
                "per E-Mail gemeldet",
                Instant.now(),
                Instant.now(),
                List.of(new ReturnItem(text(job, "sku"), text(job, "productName"),
                        menge, stueckpreis, "EUR")),
                new Customer(null, text(job, "customerEmail")),
                null);

        try {
            api.createReturn(neu);
        } catch (HttpClientErrorException.Conflict schonVorhanden) {
            // Idempotenz: Wurde der Job wiederholt, existiert die Retoure schon -> kein Fehler
            log.info("Retoure {} war bereits angelegt", returnId);
        }
    }

    // -------------------------------------------------------------------
    // Job "label-erstellen": Status NEW -> APPROVED -> LABEL_CREATED.
    // Die REST-API erzeugt dabei automatisch die Label-URL.
    // -------------------------------------------------------------------
    private void labelErstellen(JobClient client, ActivatedJob job) {
        String returnId = text(job, "returnId");

        ReturnRequest retoure = setzeStatusFolge(returnId, "APPROVED", "LABEL_CREATED");

        abschliessen(client, job, Map.of("labelUrl", String.valueOf(retoure.returnLabelUrl())));
    }

    // -------------------------------------------------------------------
    // Job "status-aktualisieren": setzt den Status aus der Variable "neuerStatus"
    // (im BPMN als Input-Mapping hinterlegt, z. B. REJECTED oder CANCELLED)
    // -------------------------------------------------------------------
    private void statusAktualisieren(JobClient client, ActivatedJob job) {
        setzeStatusFolge(text(job, "returnId"), text(job, "neuerStatus"));
        abschliessen(client, job, Map.of());
    }

    // -------------------------------------------------------------------
    // Job "erstattung-ausloesen": Status -> ACCEPTED -> REFUNDED
    // -------------------------------------------------------------------
    private void erstattungAusloesen(JobClient client, ActivatedJob job) {
        setzeStatusFolge(text(job, "returnId"), "ACCEPTED", "REFUNDED");
        abschliessen(client, job, Map.of("erstattetAm", Instant.now().toString()));
    }

    // -------------------------------------------------------------------
    // Job "kunde-benachrichtigen": Ereignis an RabbitMQ (asynchron, Publish-Subscribe).
    // Routing-Key z. B. "return.notification.label_created" -> Queue "customer-notification"
    // -------------------------------------------------------------------
    private void kundeBenachrichtigen(JobClient client, ActivatedJob job) {
        sendeBenachrichtigung(job, text(job, "benachrichtigung"));
        abschliessen(client, job, Map.of());
    }

    private void sendeBenachrichtigung(ActivatedJob job, String typ) {
        CustomerNotificationMessage nachricht = CustomerNotificationMessage.of(
                text(job, "returnId"),
                typ,
                text(job, "customerEmail"),
                text(job, "labelUrl"),
                String.valueOf(job.getProcessInstanceKey()));

        rabbitTemplate.convertAndSend(
                RabbitMqConfig.STATUS_EXCHANGE,
                RabbitMqConfig.NOTIFICATION_ROUTING_KEY_PREFIX + typ.toLowerCase(Locale.ROOT),
                nachricht);

        log.info("Kundenbenachrichtigung {} für {} an RabbitMQ gesendet", typ, nachricht.returnId());
    }

    // ===================================================================
    // Hilfsmethoden
    // ===================================================================

    // Setzt nacheinander die gewünschten Status. Ist ein Status schon erreicht
    // (z. B. weil der Job nach einem Fehler wiederholt wird), wird er übersprungen.
    // So ist der Worker idempotent (vgl. Vorlesung: "Status = bezahlt" statt "Saldo + 99 €").
    private ReturnRequest setzeStatusFolge(String returnId, String... zielStatus) {
        ReturnRequest aktuell = api.getReturnById(returnId);
        for (String ziel : zielStatus) {
            if (!ziel.equalsIgnoreCase(aktuell.status())) {
                aktuell = api.updateReturnStatus(returnId, ziel);
                log.info("Status {} -> {}", returnId, aktuell.status());
            }
        }
        return aktuell;
    }

    // Artikeldaten der (ersten) Position + Summen für Menge und Warenwert
    private static Map<String, Object> artikelVariablen(List<ReturnItem> artikel) {
        Map<String, Object> v = new HashMap<>();
        int menge = 0;
        BigDecimal wert = BigDecimal.ZERO;
        for (ReturnItem a : artikel) {
            menge += a.quantity();
            wert = wert.add(a.unitPrice().multiply(BigDecimal.valueOf(a.quantity())));
        }
        if (!artikel.isEmpty()) {
            v.put("sku", artikel.get(0).sku());
            v.put("productName", artikel.get(0).productName());
        }
        v.put("menge", menge);
        v.put("warenwert", wert.doubleValue());
        return v;
    }

    private static void abschliessen(JobClient client, ActivatedJob job, Map<String, Object> variablen) {
        client.newCompleteCommand(job.getKey()).variables(variablen).send().join();
    }

    private static String text(ActivatedJob job, String name) {
        Object wert = job.getVariablesAsMap().get(name);
        return wert == null ? null : String.valueOf(wert);
    }

    private static Number zahl(ActivatedJob job, String name) {
        Object wert = job.getVariablesAsMap().get(name);
        if (wert instanceof Number n) {
            return n;
        }
        return wert == null ? 0 : Double.valueOf(String.valueOf(wert));
    }
}
