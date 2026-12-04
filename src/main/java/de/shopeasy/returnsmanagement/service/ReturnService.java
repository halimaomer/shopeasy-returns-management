
package de.shopeasy.returnsmanagement.service;

import de.shopeasy.returnsmanagement.model.ReturnRequest;
import de.shopeasy.returnsmanagement.model.ReturnStatus;
import de.shopeasy.returnsmanagement.repository.ReturnRepository;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.List;
import java.util.Locale;

@Service
public class ReturnService {

    private final ReturnRepository returnRepository;

    // Repository über den Konstruktor einbinden
    public ReturnService(ReturnRepository returnRepository) {
        this.returnRepository = returnRepository;
    }

    // Alle Retouren abrufen
    public List<ReturnRequest> getAllReturns() {
        return returnRepository.findAll();
    }

    // Retouren nach Status, Marktplatz und Grund filtern
    public List<ReturnRequest> filterReturns(
            String status,
            String marketplace,
            String reason) {

        return returnRepository.findAll().stream()
                .filter(r -> status == null || status.isBlank()
                        || r.status().equalsIgnoreCase(status))
                .filter(r -> marketplace == null || marketplace.isBlank()
                        || r.marketplace().equalsIgnoreCase(marketplace))
                .filter(r -> reason == null || reason.isBlank()
                        || r.reason().equalsIgnoreCase(reason))
                .toList();
    }

    // Einzelne Retoure anhand der ID suchen
    public ReturnRequest getReturnById(String returnId) {
        return returnRepository.findById(returnId)
                .orElseThrow(() -> new ResponseStatusException(
                        HttpStatus.NOT_FOUND,
                        "Retoure nicht gefunden: " + returnId));
    }

    // Sprint 4: Neue Retoure anlegen, z. B. für eine per E-Mail gemeldete Retoure.
    // Eine neue Retoure startet immer im Status NEW.
    public ReturnRequest createReturn(ReturnRequest newReturn) {

        if (newReturn == null || newReturn.returnId() == null
                || newReturn.returnId().isBlank()) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Eine Retouren-ID muss angegeben werden");
        }

        if (returnRepository.findById(newReturn.returnId()).isPresent()) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Retoure existiert bereits: " + newReturn.returnId());
        }

        Instant now = Instant.now();

        ReturnRequest created = new ReturnRequest(
                newReturn.returnId(),
                newReturn.orderId(),
                newReturn.marketplace() == null ? "EMAIL" : newReturn.marketplace(),
                ReturnStatus.NEW.name(),
                newReturn.reason(),
                newReturn.reasonText(),
                newReturn.requestedAt() == null ? now : newReturn.requestedAt(),
                now,
                newReturn.items() == null ? List.of() : newReturn.items(),
                newReturn.customer(),
                null
        );

        return returnRepository.save(created);
    }

    // Status einer Retoure aktualisieren
    public ReturnRequest updateReturnStatus(String returnId, String newStatus) {

        // Prüfen, ob ein neuer Status angegeben wurde
        if (newStatus == null || newStatus.isBlank()) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Ein neuer Status muss angegeben werden");
        }

        // Retoure laden
        ReturnRequest existingReturn = getReturnById(returnId);

        ReturnStatus currentStatus;
        ReturnStatus targetStatus;

        try {
            // Statuswerte in Enum-Werte umwandeln
            currentStatus = ReturnStatus.valueOf(
                    existingReturn.status().trim().toUpperCase(Locale.ROOT));

            targetStatus = ReturnStatus.valueOf(
                    newStatus.trim().toUpperCase(Locale.ROOT));

        } catch (IllegalArgumentException exception) {
            throw new ResponseStatusException(
                    HttpStatus.BAD_REQUEST,
                    "Ungültiger Retourenstatus");
        }

        // Prüfen, ob der gewünschte Statusübergang erlaubt ist
        if (!currentStatus.canTransitionTo(targetStatus)) {
            throw new ResponseStatusException(
                    HttpStatus.CONFLICT,
                    "Statuswechsel von " + currentStatus
                            + " zu " + targetStatus + " ist nicht erlaubt");
        }

        // Vorhandene Label-URL übernehmen
        String labelUrl = existingReturn.returnLabelUrl();

        // Beim Status LABEL_CREATED automatisch ein Versandlabel erzeugen
        if (targetStatus == ReturnStatus.LABEL_CREATED
                && (labelUrl == null || labelUrl.isBlank())) {

            labelUrl = "https://labels.example.com/"
                    + existingReturn.returnId() + ".pdf";
        }

        // Neue Retoure mit aktualisiertem Status und Label-URL erstellen
        ReturnRequest updatedReturn = new ReturnRequest(
                existingReturn.returnId(),
                existingReturn.orderId(),
                existingReturn.marketplace(),
                targetStatus.name(),
                existingReturn.reason(),
                existingReturn.reasonText(),
                existingReturn.requestedAt(),
                Instant.now(),
                existingReturn.items(),
                existingReturn.customer(),
                labelUrl
        );

        // Aktualisierte Retoure speichern
        returnRepository.save(updatedReturn);

        return updatedReturn;
    }
}
