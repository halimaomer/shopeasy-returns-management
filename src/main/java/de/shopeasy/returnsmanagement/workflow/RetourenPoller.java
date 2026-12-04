package de.shopeasy.returnsmanagement.workflow;

import de.shopeasy.returnsmanagement.client.ReturnApiClient;
import de.shopeasy.returnsmanagement.model.ReturnRequest;

import io.camunda.client.CamundaClient;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

// Sprint 4: Eingangskanal "REST" (Marktplätze Amazon/Zalando).
//
// Integrationsstil laut Vorlesung: Pull / Polling. Der Poller fragt regelmäßig
// GET /returns?status=NEW ab und schickt für jede neue Retoure die Nachricht
// "retourenmeldung" an Camunda (kanal = "REST", returnId). Diese Nachricht löst das
// Startereignis "Anmeldung eingegangen" aus, also startet eine neue Prozessinstanz.
//
// Per E-Mail gemeldete Retouren (marketplace = EMAIL) werden übersprungen, weil sie
// bereits in einer eigenen Prozessinstanz stecken (die Mail hat den Prozess gestartet).
@Component
@ConditionalOnProperty(name = "shopeasy.poller.enabled", havingValue = "true", matchIfMissing = true)
public class RetourenPoller {

    private static final Logger log = LoggerFactory.getLogger(RetourenPoller.class);
    public static final String NACHRICHT_ANMELDUNG = "retourenmeldung";

    private final CamundaClient camunda;
    private final ReturnApiClient api;
    private final DemoSzenarien demo;

    // Merkt sich, für welche Retouren schon ein Prozess gestartet wurde (keine Duplikate)
    private final Set<String> bekannt = ConcurrentHashMap.newKeySet();
    private volatile boolean bereit = false;

    public RetourenPoller(CamundaClient camunda, ReturnApiClient api, DemoSzenarien demo) {
        this.camunda = camunda;
        this.api = api;
        this.demo = demo;
    }

    // Die Testdaten aus Sprint 2, die beim Start schon im Status NEW sind, werden nur
    // vermerkt und nicht gestartet. Sonst würde bei jedem Neustart der App ein
    // doppelter Prozess entstehen. Neue Retouren für die Demo kommen über /demo/szenario.
    @EventListener(ApplicationReadyEvent.class)
    public void merkeBestehendeRetouren() {
        api.filterReturns("NEW", null, null).forEach(r -> bekannt.add(r.returnId()));
        bereit = true;
        log.info("Retouren-Poller bereit, {} bestehende Retouren ignoriert", bekannt.size());
    }

    @Scheduled(fixedDelayString = "${shopeasy.poller.interval-ms:15000}", initialDelay = 5000)
    public void neueRetourenAbholen() {
        if (!bereit) {
            return;
        }
        try {
            for (ReturnRequest retoure : api.filterReturns("NEW", null, null)) {
                if ("EMAIL".equalsIgnoreCase(retoure.marketplace())
                        || !bekannt.add(retoure.returnId())) {
                    continue;
                }
                starteProzess(retoure.returnId());
            }
        } catch (Exception fehler) {
            // z. B. Camunda nicht erreichbar: beim nächsten Durchlauf erneut versuchen
            log.warn("Polling fehlgeschlagen: {}", fehler.getMessage());
        }
    }

    private void starteProzess(String returnId) {
        Map<String, Object> variablen = new HashMap<>();
        variablen.put("kanal", "REST");
        variablen.put("returnId", returnId);
        variablen.putAll(demo.zusatzVariablen(returnId));

        try {
            // Nachricht "retourenmeldung" an Camunda: löst das Nachrichten-Startereignis
            // "Anmeldung eingegangen" aus (wie im Soll-Prozess)
            camunda.newPublishMessageCommand()
                    .messageName(NACHRICHT_ANMELDUNG)
                    .correlationKey(returnId)
                    .variables(variablen)
                    .send()
                    .join();

            log.info("Retourenmeldung {} an Camunda gesendet (Prozess startet)", returnId);
        } catch (Exception fehler) {
            bekannt.remove(returnId); // beim nächsten Polling nochmal versuchen
            throw fehler;
        }
    }
}
