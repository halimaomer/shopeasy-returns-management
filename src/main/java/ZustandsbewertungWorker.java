import io.camunda.client.CamundaClient;
import io.camunda.client.api.response.ActivatedJob;
import io.camunda.client.api.worker.JobClient;
import io.grpc.ManagedChannel;
import io.grpc.ManagedChannelBuilder;
import io.grpc.StatusRuntimeException;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// Sprint 4: Job Worker (Adapter) für den Service Task "Warenzustand bewerten (gRPC)".
//
// Läuft als eigenes kleines Programm neben dem gRPC-Server. Er liegt im Standard-Package,
// weil die vorgegebene article_condition_service.proto kein Java-Package festlegt und
// Klassen aus dem Standard-Package in Java nur von dort aus benutzt werden können.
//
// Ablauf pro Job (Job-Typ "zustand-bewerten"):
//   1. Retourenstatus per REST auf RECEIVED und INSPECTED setzen (Ware ist da und erfasst)
//   2. gRPC-Aufruf CheckCondition mit dem Zustand aus dem Lager-Formular (synchron, 3 s Timeout)
//   3. Ergebnis (ACCEPT / REJECT / MANUAL_REVIEW) als Prozessvariable "decision" zurückgeben
//
// Fehlerbehandlung:
//   - gRPC-Service nicht erreichbar -> Job wird bis zu 3-mal wiederholt (wachsender Abstand)
//   - danach BPMN-Fehler "SERVICE_NICHT_ERREICHBAR" -> im Prozess fängt ein Fehler-Event
//     das ab und ein Mensch entscheidet manuell (der Prozess bleibt NICHT hängen)
//
// Start:  .\mvnw.cmd -q compile exec:java "-Dexec.mainClass=ZustandsbewertungWorker"
public class ZustandsbewertungWorker {

    private static final String JOB_TYP = "zustand-bewerten";
    private static final String FEHLERCODE = "SERVICE_NICHT_ERREICHBAR";

    private static final String API = System.getProperty("shopeasy.api", "http://localhost:8081");
    private static final String GRPC_HOST = System.getProperty("grpc.host", "localhost");
    private static final int GRPC_PORT = Integer.getInteger("grpc.port", 9090);

    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3)).build();

    private static ArticleConditionServiceGrpc.ArticleConditionServiceBlockingStub grpc;

    public static void main(String[] args) throws Exception {

        ManagedChannel kanal = ManagedChannelBuilder
                .forAddress(GRPC_HOST, GRPC_PORT)
                .usePlaintext()
                .build();
        grpc = ArticleConditionServiceGrpc.newBlockingStub(kanal);

        CamundaClient camunda = CamundaClient.newClientBuilder()
                .restAddress(URI.create(System.getProperty("camunda.rest", "http://localhost:8080")))
                .grpcAddress(URI.create(System.getProperty("camunda.grpc", "http://localhost:26500")))
                .preferRestOverGrpc(false)
                .build();

        var worker = camunda.newWorker()
                .jobType(JOB_TYP)
                .handler(ZustandsbewertungWorker::bearbeite)
                .name("shopeasy-zustandsbewertung")
                .timeout(Duration.ofSeconds(30))
                .open();

        System.out.println("Zustandsbewertungs-Worker läuft (Job-Typ '" + JOB_TYP + "', gRPC "
                + GRPC_HOST + ":" + GRPC_PORT + "). Beenden mit Strg+C.");

        CountDownLatch ende = new CountDownLatch(1);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            worker.close();
            camunda.close();
            kanal.shutdown();
            ende.countDown();
        }));
        ende.await();
    }

    private static void bearbeite(JobClient client, ActivatedJob job) {
        Map<String, Object> v = job.getVariablesAsMap();
        String returnId = String.valueOf(v.get("returnId"));

        try {
            // 1. Status: Ware ist angekommen und wurde im Lager erfasst
            String status = holeStatus(returnId);
            if ("LABEL_CREATED".equals(status)) {
                status = setzeStatus(returnId, "RECEIVED");
            }
            if ("RECEIVED".equals(status)) {
                status = setzeStatus(returnId, "INSPECTED");
            }

            // 2. gRPC-Anfrage aus den Angaben im Lager-Formular bauen
            var anfrage = ArticleConditionServiceOuterClass.ConditionCheckRequest.newBuilder()
                    .setReturnId(returnId)
                    .setSku(String.valueOf(v.getOrDefault("sku", "")))
                    .setObservedCondition(ArticleConditionServiceOuterClass.ObservedCondition
                            .valueOf(String.valueOf(v.getOrDefault("observedCondition", "AS_NEW"))))
                    .setTagsPresent(Boolean.TRUE.equals(v.get("tagsPresent")))
                    .setOriginalPackaging(Boolean.TRUE.equals(v.get("originalPackaging")))
                    .setInspectorNote(String.valueOf(v.getOrDefault("inspectorNote", "")))
                    .setInspectedAt(Instant.now().toString());
            if (Boolean.TRUE.equals(v.get("fotoVorhanden"))) {
                anfrage.addImageUrls("https://images.example.com/" + returnId + ".jpg");
            }

            var antwort = grpc.withDeadlineAfter(3, TimeUnit.SECONDS).checkCondition(anfrage.build());
            String entscheidung = antwort.getDecision().name();

            // Grenzfall oder hohes Missbrauchsrisiko -> Status MANUAL_REVIEW
            boolean risikoHoch = "HOCH".equals(v.get("missbrauchsrisiko"));
            if ("MANUAL_REVIEW".equals(entscheidung) || ("ACCEPT".equals(entscheidung) && risikoHoch)) {
                if ("INSPECTED".equals(holeStatus(returnId))) {
                    setzeStatus(returnId, "MANUAL_REVIEW");
                }
            }

            Map<String, Object> ergebnis = new HashMap<>();
            ergebnis.put("decision", entscheidung);
            ergebnis.put("decisionReason", antwort.getReason());
            ergebnis.put("confidence", antwort.getConfidenceScore());
            client.newCompleteCommand(job.getKey()).variables(ergebnis).send().join();

            System.out.println(returnId + ": gRPC-Bewertung " + entscheidung + " (" + antwort.getReason() + ")");

        } catch (StatusRuntimeException grpcFehler) {
            // gRPC-Service antwortet nicht (z. B. Server gestoppt) oder lehnt die Anfrage ab
            int verbleibend = job.getRetries() - 1;
            if (verbleibend > 0) {
                System.out.println(returnId + ": gRPC-Fehler " + grpcFehler.getStatus().getCode()
                        + ", neuer Versuch (" + verbleibend + " übrig)");
                client.newFailCommand(job.getKey())
                        .retries(verbleibend)
                        .retryBackoff(Duration.ofSeconds(5))
                        .errorMessage("gRPC: " + grpcFehler.getStatus())
                        .send().join();
            } else {
                System.out.println(returnId + ": gRPC-Service dauerhaft nicht erreichbar -> BPMN-Fehler");
                client.newThrowErrorCommand(job.getKey())
                        .errorCode(FEHLERCODE)
                        .errorMessage("Zustandsprüfung nicht möglich: " + grpcFehler.getStatus().getCode())
                        .variables(Map.of(
                                "decision", "KEINE",
                                "decisionReason", "Prüf-Service nicht erreichbar ("
                                        + grpcFehler.getStatus().getCode() + ")"))
                        .send().join();
            }
        } catch (Exception technischerFehler) {
            // z. B. REST-API nicht erreichbar -> Retry, danach Incident in Operate
            int verbleibend = Math.max(job.getRetries() - 1, 0);
            client.newFailCommand(job.getKey())
                    .retries(verbleibend)
                    .retryBackoff(Duration.ofSeconds(10))
                    .errorMessage(technischerFehler.getClass().getSimpleName() + ": "
                            + technischerFehler.getMessage())
                    .send().join();
        }
    }

    // ---------------- REST-Hilfsmethoden (Java HttpClient) ----------------

    private static final Pattern STATUS = Pattern.compile("\"status\"\\s*:\\s*\"(\\w+)\"");

    private static String holeStatus(String returnId) throws Exception {
        var antwort = HTTP.send(HttpRequest.newBuilder(URI.create(API + "/returns/" + returnId))
                .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
        return leseStatus(antwort);
    }

    private static String setzeStatus(String returnId, String neu) throws Exception {
        var antwort = HTTP.send(HttpRequest.newBuilder(URI.create(API + "/returns/" + returnId + "/status"))
                        .timeout(Duration.ofSeconds(5))
                        .header("Content-Type", "application/json")
                        .method("PATCH", HttpRequest.BodyPublishers.ofString("{\"status\":\"" + neu + "\"}"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        System.out.println(returnId + ": Status -> " + neu);
        return leseStatus(antwort);
    }

    private static String leseStatus(HttpResponse<String> antwort) {
        if (antwort.statusCode() >= 300) {
            throw new IllegalStateException("REST-API antwortet " + antwort.statusCode() + ": " + antwort.body());
        }
        Matcher m = STATUS.matcher(antwort.body());
        return m.find() ? m.group(1).toUpperCase(Locale.ROOT) : "";
    }
}
