package de.shopeasy.returnsmanagement.messaging;

import java.time.Instant;
import java.util.UUID;

// Sprint 4: Ereignis "Kunde soll benachrichtigt werden" (Event Notification).
// Wird vom Workflow (Job Worker "kunde-benachrichtigen") an RabbitMQ geschickt.
// Ein späteres E-Mail-System kann die Queue "customer-notification" lesen.
public record CustomerNotificationMessage(
        String messageId,       // eindeutige ID, damit ein Empfänger Duplikate erkennen kann
        String returnId,        // betroffene Retoure
        String type,            // z. B. LABEL_CREATED, REJECTED, REFUNDED
        String customerEmail,   // an wen die Nachricht gehen soll
        String labelUrl,        // nur bei LABEL_CREATED gefüllt
        String processInstance, // Prozessinstanz in Camunda (zur Nachverfolgung)
        Instant occurredAt      // Zeitpunkt des Ereignisses
) {

    public static CustomerNotificationMessage of(String returnId, String type,
                                                 String customerEmail, String labelUrl,
                                                 String processInstance) {
        return new CustomerNotificationMessage(
                UUID.randomUUID().toString(),
                returnId,
                type,
                customerEmail,
                labelUrl,
                processInstance,
                Instant.now()
        );
    }
}
