package com.ledgerguard.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "ledgerguard.outbox.kafka-enabled", havingValue = "true")
class KafkaOutboxTransport implements OutboxTransport {

    private final KafkaTemplate<String, String> kafkaTemplate;
    private final ObjectMapper objectMapper;
    private final String topic;

    KafkaOutboxTransport(
            KafkaTemplate<String, String> kafkaTemplate,
            ObjectMapper objectMapper,
            @Value("${ledgerguard.outbox.topic:ledgerguard.domain.events}") String topic) {
        this.kafkaTemplate = kafkaTemplate;
        this.objectMapper = objectMapper;
        this.topic = topic;
    }

    @Override
    public void publish(OutboxEventEnvelope envelope) {
        if (envelope == null || envelope.eventId() == null) {
            throw new IllegalArgumentException("OutboxEventEnvelope and eventId must not be null");
        }
        String key = envelope.aggregateId() != null
                ? envelope.aggregateId().toString()
                : envelope.eventId().toString();
        String json;
        try {
            json = objectMapper.writeValueAsString(envelope);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Failed to serialize outbox envelope " + envelope.eventId(), ex);
        }

        try {
            kafkaTemplate.send(topic, key, json).get(5, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while publishing outbox event " + envelope.eventId(), ex);
        } catch (ExecutionException | TimeoutException ex) {
            throw new IllegalStateException("Kafka publish failed for outbox event " + envelope.eventId(), ex);
        }
    }
}
