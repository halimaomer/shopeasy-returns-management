package de.shopeasy.returnsmanagement.workflow;

import de.shopeasy.returnsmanagement.messaging.RabbitMqConfig;
import de.shopeasy.returnsmanagement.messaging.StatusUpdateMessage;

import io.camunda.client.CamundaClient;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.core.Binding;
import org.springframework.amqp.core.BindingBuilder;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.core.TopicExchange;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.Map;

// Sprint 4: Zwischenereignis "Ware eingegangen" im Prozess.
//
// Das Lager (WMS) meldet den Wareneingang wie in Sprint 2 als Status-Nachricht
// "RECEIVED" an RabbitMQ (Exchange returns.status, Routing-Key return.status.received).
// Publish-Subscribe: Dieselbe Nachricht bekommen zwei Empfänger:
//   1. der bestehende status-updater (setzt den Status in der REST-API)
//   2. dieser Listener: er gibt die Nachricht "ware-eingegangen" an Camunda weiter.
//      Camunda ordnet sie über die returnId (Correlation Key) der wartenden
//      Prozessinstanz zu -> das Event-Gateway "Rücksendung abwarten" geht weiter.
@Configuration
@ConditionalOnProperty(name = "shopeasy.camunda.workers-enabled", havingValue = "true", matchIfMissing = true)
public class WareneingangListener {

    private static final Logger log = LoggerFactory.getLogger(WareneingangListener.class);

    public static final String QUEUE = "workflow-ware-eingang";
    public static final String NACHRICHT = "ware-eingegangen";

    private final CamundaClient camunda;

    public WareneingangListener(CamundaClient camunda) {
        this.camunda = camunda;
    }

    @Bean
    public Queue wareEingangQueue() {
        return QueueBuilder.durable(QUEUE).build();
    }

    @Bean
    public Binding wareEingangBinding(TopicExchange statusExchange) {
        return BindingBuilder.bind(wareEingangQueue())
                .to(statusExchange)
                .with(RabbitMqConfig.ROUTING_KEY_PREFIX + "received");
    }

    @RabbitListener(queues = QUEUE)
    public void onWareEingegangen(StatusUpdateMessage nachricht) {
        camunda.newPublishMessageCommand()
                .messageName(NACHRICHT)
                .correlationKey(nachricht.returnId())
                .timeToLive(Duration.ofMinutes(10))
                .variables(Map.of("wareneingangGemeldetVon", String.valueOf(nachricht.source())))
                .send()
                .join();

        log.info("Wareneingang {} (Quelle {}) an Camunda weitergegeben", nachricht.returnId(), nachricht.source());
    }
}
