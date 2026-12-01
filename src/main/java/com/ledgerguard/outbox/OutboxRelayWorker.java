package com.ledgerguard.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ledgerguard.shared.AuditHelper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

@Slf4j
@Component
@ConditionalOnProperty(name = "ledgerguard.outbox.enabled", havingValue = "true", matchIfMissing = true)
@RequiredArgsConstructor
class OutboxRelayWorker {

    static final int MAX_ATTEMPTS = 5;

    private final OutboxEventRepository outboxEventRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final ObjectMapper objectMapper;
    private final AuditHelper auditHelper;

    @Scheduled(fixedDelayString = "${ledgerguard.outbox.poll-ms:500}")
    @Transactional
    public void relayPendingEvents() {
        List<OutboxEventEntity> batch = outboxEventRepository.findPendingBatchForUpdate();
        if (batch.isEmpty()) {
            return;
        }

        Instant now = auditHelper.now();
        for (OutboxEventEntity event : batch) {
            try {
                String payloadJson = objectMapper.writeValueAsString(event.getPayload());
                eventPublisher.publishEvent(new OutboxMessage(
                        event.getId(),
                        event.getAggregateType(),
                        event.getAggregateId(),
                        event.getEventType(),
                        payloadJson
                ));
                event.setStatus(OutboxStatus.PUBLISHED);
            } catch (Exception ex) {
                int attempts = event.getRetryCount() + 1;
                event.setRetryCount(attempts);
                if (attempts >= MAX_ATTEMPTS) {
                    event.setStatus(OutboxStatus.DEAD_LETTER);
                    log.error("Outbox event {} moved to DEAD_LETTER after {} attempts", event.getId(), attempts, ex);
                } else {
                    long backoffSeconds = 1L << attempts;
                    event.setNextAttemptAt(now.plusSeconds(backoffSeconds));
                    log.warn("Outbox event {} publish failed (attempt {}/{}), retrying in {}s",
                            event.getId(), attempts, MAX_ATTEMPTS, backoffSeconds, ex);
                }
            }
        }
        outboxEventRepository.saveAll(batch);
    }

    @Configuration
    @EnableScheduling
    @ConditionalOnProperty(name = "ledgerguard.outbox.enabled", havingValue = "true", matchIfMissing = true)
    static class OutboxSchedulingConfig {
    }
}
