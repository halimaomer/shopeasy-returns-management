package de.shopeasy.returnsmanagement.workflow;

import de.shopeasy.returnsmanagement.model.Customer;
import de.shopeasy.returnsmanagement.model.Order;
import de.shopeasy.returnsmanagement.model.ReturnItem;
import de.shopeasy.returnsmanagement.model.ReturnRequest;
import de.shopeasy.returnsmanagement.repository.OrderRepository;
import de.shopeasy.returnsmanagement.repository.ReturnRepository;
import de.shopeasy.returnsmanagement.messaging.StatusUpdateMessage;
import de.shopeasy.returnsmanagement.messaging.StatusUpdateProducer;

import io.camunda.client.CamundaClient;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

// Sprint 4: Testdaten-Generator für die Vorführung.
// Simuliert "Amazon/Zalando meldet eine neue Retoure": legt eine Bestellung und eine
// Retoure im Status NEW an. Der Retouren-Poller findet sie beim nächsten Durchlauf
// und startet den Prozess automatisch.
//
// Aufruf z. B. in PowerShell:
//   Invoke-RestMethod -Method Post http://localhost:8081/demo/szenario/standard
@RestController
@RequestMapping("/demo")
public class DemoController {

    private final ReturnRepository returns;
    private final OrderRepository orders;
    private final DemoSzenarien demo;
    private final ObjectProvider<CamundaClient> camunda;
    private final StatusUpdateProducer statusProducer;
    // Startwert aus der Uhrzeit, damit sich IDs nach einem Neustart der App nicht wiederholen
    // (sonst könnte eine alte, noch wartende Prozessinstanz dieselbe returnId haben)
    private final AtomicInteger zaehler = new AtomicInteger((int) (Instant.now().getEpochSecond() % 9000) + 1000);

    public DemoController(ReturnRepository returns, OrderRepository orders, DemoSzenarien demo,
                          ObjectProvider<CamundaClient> camunda, StatusUpdateProducer statusProducer) {
        this.returns = returns;
        this.orders = orders;
        this.demo = demo;
        this.camunda = camunda;
        this.statusProducer = statusProducer;
    }

    // Eingangskanal E-Mail: Eine Kunden-Mail geht im Retouren-Postfach ein.
    // Die Mail wird an Camunda als Nachricht "retourenmeldung" (kanal = MAIL) gemeldet.
    // Im Prozess landet sie bei der Sachbearbeitung ("Retoure aus Mail erfassen"),
    // weil das Auslesen der Mail in Sprint 4 noch manuell passiert.
    //   Invoke-RestMethod -Method Post http://localhost:8081/demo/mail
    @PostMapping("/mail")
    public Map<String, Object> mailEingang(@RequestParam(required = false) String text,
                                           @RequestParam(required = false) String von) {
        String mailText = text != null ? text
                : "Hallo, ich möchte meine Bestellung ORD-2026-10021 (Hose Chino, SH-CHN-310-32) "
                  + "zurückgeben, sie ist leider zu groß. Viele Grüße, Max Muster (max.muster@example.com)";
        String absender = von != null ? von : "max.muster@example.com";

        String mailId = "MAIL-" + UUID.randomUUID().toString().substring(0, 8);
        client().newPublishMessageCommand()
                .messageName(RetourenPoller.NACHRICHT_ANMELDUNG)
                .correlationKey(mailId)
                .variables(Map.of("kanal", "MAIL", "mailId", mailId,
                        "mailAbsender", absender, "mailText", mailText))
                .send()
                .join();

        Map<String, Object> antwort = new LinkedHashMap<>();
        antwort.put("mailId", mailId);
        antwort.put("erwartet", "Aufgabe 'Retoure aus Mail erfassen' in der Tasklist");
        return antwort;
    }

    // Lager meldet: Paket ist angekommen. Wie in Sprint 2 als Status-Nachricht RECEIVED
    // über RabbitMQ (Quelle WAREHOUSE). Der WareneingangListener gibt sie an Camunda weiter.
    //   Invoke-RestMethod -Method Post http://localhost:8081/demo/ware-eingang/RET-DEMO-0001
    @PostMapping("/ware-eingang/{returnId}")
    public Map<String, Object> wareEingang(@PathVariable String returnId) {
        statusProducer.send(StatusUpdateMessage.of(returnId, "RECEIVED", "WAREHOUSE"));
        Map<String, Object> antwort = new LinkedHashMap<>();
        antwort.put("returnId", returnId);
        antwort.put("gesendet", "RabbitMQ return.status.received (Quelle WAREHOUSE)");
        return antwort;
    }

    private CamundaClient client() {
        CamundaClient c = camunda.getIfAvailable();
        if (c == null) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "Camunda-Anbindung ist deaktiviert");
        }
        return c;
    }

    @PostMapping("/szenario/{name}")
    public Map<String, Object> szenarioAnlegen(@PathVariable String name) {

        // Artikel, Preis, Menge und Alter der Bestellung je Szenario
        String sku;
        String produkt;
        String preis;
        int menge = 1;
        int tageSeitBestellung = 5;
        String marktplatz = "ZALANDO";
        String grund = "SIZE_TOO_SMALL";
        Map<String, Object> zusatz = Map.of();
        String erwartet;

        switch (name.toLowerCase()) {
            case "standard" -> {
                sku = "SH-BLZ-042-M"; produkt = "Blazer Slim Fit"; preis = "89.90";
                erwartet = "zulässig -> Label -> Wareneingang -> Bewertung";
            }
            case "webshop" -> {
                // Anmeldung im eigenen ShopEasy-Webshop: landet genauso in der Retouren-API
                // wie eine Marktplatz-Retoure und nimmt deshalb denselben REST-Weg im Prozess
                sku = "SH-HMD-120-M"; produkt = "Business Hemd"; preis = "49.90";
                marktplatz = "WEBSHOP"; grund = "SIZE_TOO_LARGE";
                erwartet = "Webshop-Retoure -> REST-Eingang wie Marktplatz -> Label -> Wareneingang";
            }
            case "verdacht" -> {
                sku = "SH-LJK-900-M"; produkt = "Lederjacke Premium"; preis = "449.00";
                marktplatz = "AMAZON"; grund = "NOT_AS_DESCRIBED";
                erwartet = "Warenwert > 300 EUR -> Verdachtsfall manuell prüfen";
            }
            case "frist" -> {
                sku = "SH-JNS-220-32"; produkt = "Slim Jeans"; preis = "69.90";
                tageSeitBestellung = 45; grund = "CHANGED_MIND";
                erwartet = "älter als 30 Tage -> unzulässig -> automatisch abgelehnt";
            }
            case "fristablauf" -> {
                sku = "SH-TSH-101-L"; produkt = "Basic T-Shirt"; preis = "19.90"; menge = 2;
                marktplatz = "AMAZON"; grund = "WRONG_ITEM";
                zusatz = Map.of("fristDauer", "PT1M");
                erwartet = "Ware kommt nicht an -> nach 1 Minute (statt 14 Tagen) automatisch geschlossen";
            }
            default -> throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Unbekanntes Szenario. Erlaubt: standard, webshop, verdacht, frist, fristablauf");
        }

        int nr = zaehler.getAndIncrement();
        String returnId = String.format("RET-DEMO-%04d", nr);
        String orderId = String.format("ORD-DEMO-%04d", nr);
        Instant jetzt = Instant.now();

        List<ReturnItem> artikel = List.of(
                new ReturnItem(sku, produkt, menge, new BigDecimal(preis), "EUR"));

        orders.save(new Order(orderId, marktplatz, "CUST-DEMO",
                jetzt.minus(Duration.ofDays(tageSeitBestellung)), artikel));

        demo.merke(returnId, zusatz);

        returns.save(new ReturnRequest(returnId, orderId, marktplatz, "NEW", grund,
                "Demo-Szenario " + name, jetzt, jetzt, artikel,
                new Customer("CUST-DEMO", "kunde.demo@example.com"), null));

        Map<String, Object> antwort = new LinkedHashMap<>();
        antwort.put("returnId", returnId);
        antwort.put("orderId", orderId);
        antwort.put("szenario", name);
        antwort.put("erwartet", erwartet);
        antwort.put("hinweis", "Der Poller startet den Prozess in spätestens 15 Sekunden.");
        return antwort;
    }
}
