package de.shopeasy.returnsmanagement.workflow;

import io.camunda.client.api.response.ActivatedJob;
import io.camunda.client.api.worker.JobClient;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;

// Sprint 4: Gemeinsame Fehlerbehandlung für alle Job Worker.
//
// Idee (vgl. Vorlesung "Fallacies of Distributed Computing": das Netz ist NICHT zuverlässig):
// Ein technischer Fehler (z. B. REST-Service nicht erreichbar) wird NICHT einfach ignoriert,
// sondern an Camunda gemeldet. Camunda versucht den Job dann erneut (Retry).
// Jeder Service Task hat im BPMN retries="3". Nach jedem Fehlversuch zählen wir eins herunter
// und warten etwas länger (wachsender Abstand). Bei 0 Versuchen erzeugt Camunda einen
// "Incident", der in Operate sichtbar ist und nach der Fehlerbehebung per Klick erneut
// ausgeführt werden kann.
final class JobFehlerbehandlung {

    private static final Logger log = LoggerFactory.getLogger(JobFehlerbehandlung.class);

    private JobFehlerbehandlung() {
    }

    static void technischerFehler(JobClient client, ActivatedJob job, Exception fehler) {

        int verbleibend = Math.max(job.getRetries() - 1, 0);

        // Wachsender Abstand: 5 s, 10 s, 15 s ...
        Duration wartezeit = Duration.ofSeconds(5L * (3 - Math.min(verbleibend, 2)));

        String meldung = fehler.getClass().getSimpleName() + ": " + fehler.getMessage();

        log.warn("Job '{}' (Instanz {}) fehlgeschlagen, noch {} Versuch(e): {}",
                job.getType(), job.getProcessInstanceKey(), verbleibend, meldung);

        client.newFailCommand(job.getKey())
                .retries(verbleibend)
                .retryBackoff(wartezeit)
                .errorMessage(meldung)
                .send()
                .join();
    }
}
