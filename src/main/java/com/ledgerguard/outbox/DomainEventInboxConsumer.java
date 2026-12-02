package com.ledgerguard.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ledgerguard.shared.AuditHelper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@ConditionalOnProperty(name = "ledgerguard.outbox.kafka-enabled", havingValue = "true")
class DomainEventInboxConsumer {

    private final ProcessedInboxEventRepository processedInboxEventRepository;
    private final ObjectMapper objectMapper;
    private final AuditHelper auditHelper;
    private final String consumerGroup;

    DomainEventInboxConsumer(
            ProcessedInboxEventRepository processedInboxEventRepository,
            ObjectMapper objectMapper,
            AuditHelper auditHelper,
            @Value("${spring.kafka.consumer.group-id:ledgerguard-outbox-consumer}") String consumerGroup) {
        this.processedInboxEventRepository = processedInboxEventRepository;
        this.objectMapper = objectMapper;
        this.auditHelper = auditHelper;
        this.consumerGroup = consumerGroup;
    }

    @KafkaListener(
            topics = "${ledgerguard.outbox.topic:ledgerguard.domain.events}",
            groupId = "${spring.kafka.consumer.group-id:ledgerguard-outbox-consumer}")
    public void onMessage(String rawEnvelope) {
        OutboxEventEnvelope envelope;
        try {
            envelope = objectMapper.readValue(rawEnvelope, OutboxEventEnvelope.class);
        } catch (JsonProcessingException ex) {
            throw new IllegalArgumentException("Failed to deserialize outbox event envelope", ex);
        }

        if (processedInboxEventRepository.existsById(envelope.eventId())) {
            log.debug("Skipping duplicate inbox event {}", envelope.eventId());
            return;
        }

        try {
            processedInboxEventRepository.saveAndFlush(new ProcessedInboxEventEntity(
                    envelope.eventId(),
                    consumerGroup,
                    envelope.eventType(),
                    envelope.aggregateId(),
                    auditHelper.now()));
        } catch (DataIntegrityViolationException ex) {
            log.debug("Skipping concurrently deduplicated inbox event {}", envelope.eventId());
            return;
        }

        log.info("Processed inbox event {} ({}) for aggregate {}",
                envelope.eventId(), envelope.eventType(), envelope.aggregateId());
    }
}
