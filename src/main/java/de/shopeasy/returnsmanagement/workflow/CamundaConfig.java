package de.shopeasy.returnsmanagement.workflow;

import io.camunda.client.CamundaClient;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.net.URI;

// Sprint 4: Verbindung zur Workflow-Engine (Camunda 8 / Zeebe).
// Der CamundaClient ist die Schnittstelle, über die unsere Anwendung
// Prozessinstanzen startet und Jobs (Service Tasks) abholt und abschließt.
@Configuration
@EnableScheduling
@ConditionalOnProperty(name = "shopeasy.camunda.workers-enabled", havingValue = "true", matchIfMissing = true)
public class CamundaConfig {

    @Bean(destroyMethod = "close")
    public CamundaClient camundaClient(
            @Value("${shopeasy.camunda.rest-address}") String restAddress,
            @Value("${shopeasy.camunda.grpc-address}") String grpcAddress) {

        // Camunda 8 Run läuft lokal ohne Anmeldung, daher kein CredentialsProvider nötig
        return CamundaClient.newClientBuilder()
                .restAddress(URI.create(restAddress))
                .grpcAddress(URI.create(grpcAddress))
                .preferRestOverGrpc(false)
                .build();
    }
}
