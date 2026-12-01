package com.ledgerguard.outbox;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ledgerguard.shared.AuditHelper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
@RequiredArgsConstructor
class TransactionalOutboxService implements OutboxPublisher {

    private final OutboxEventRepository outboxEventRepository;
    private final ObjectMapper objectMapper;
    private final AuditHelper auditHelper;

    @Override
    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueue(String aggregateType, UUID aggregateId, String eventType, Object payload) {
        if (aggregateType == null || aggregateType.isBlank()) {
            throw new IllegalArgumentException("aggregateType must not be blank");
        }
        if (aggregateId == null) {
            throw new IllegalArgumentException("aggregateId must not be null");
        }
        if (eventType == null || eventType.isBlank()) {
            throw new IllegalArgumentException("eventType must not be blank");
        }
        if (payload == null) {
            throw new IllegalArgumentException("payload must not be null");
        }

        JsonNode jsonPayload = toJsonNode(payload, eventType);

        OutboxEventEntity entity = new OutboxEventEntity(
                aggregateType,
                aggregateId,
                eventType,
                jsonPayload,
                auditHelper.now()
        );
        outboxEventRepository.save(entity);
    }

    private JsonNode toJsonNode(Object payload, String eventType) {
        if (payload instanceof JsonNode node) {
            return node;
        }
        if (payload instanceof String jsonString) {
            try {
                return objectMapper.readTree(jsonString);
            } catch (JsonProcessingException ex) {
                throw new IllegalStateException("Invalid JSON payload for event " + eventType, ex);
            }
        }
        return objectMapper.valueToTree(payload);
    }
}
