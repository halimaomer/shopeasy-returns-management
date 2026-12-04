package de.shopeasy.returnsmanagement.workflow;

import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

// Sprint 4: Merkt sich für Demo-Retouren zusätzliche Prozessvariablen,
// z. B. eine verkürzte Rücksendefrist (fristDauer = "PT1M" statt 14 Tage),
// damit man den Timer in der Vorführung live sehen kann.
@Component
public class DemoSzenarien {

    private final Map<String, Map<String, Object>> zusatz = new ConcurrentHashMap<>();

    public void merke(String returnId, Map<String, Object> variablen) {
        zusatz.put(returnId, variablen);
    }

    public Map<String, Object> zusatzVariablen(String returnId) {
        return zusatz.getOrDefault(returnId, Map.of());
    }
}
