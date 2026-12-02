package com.ledgerguard.outbox;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Component;

@Component
@ConditionalOnProperty(name = "ledgerguard.outbox.kafka-enabled", havingValue = "false", matchIfMissing = true)
@RequiredArgsConstructor
class InMemoryOutboxTransport implements OutboxTransport {

    private final ApplicationEventPublisher eventPublisher;

    @Override
    public void publish(OutboxEventEnvelope envelope) {
        eventPublisher.publishEvent(new OutboxMessage(
                envelope.eventId(),
                envelope.aggregateType(),
                envelope.aggregateId(),
                envelope.eventType(),
                envelope.payload()));
    }
}
