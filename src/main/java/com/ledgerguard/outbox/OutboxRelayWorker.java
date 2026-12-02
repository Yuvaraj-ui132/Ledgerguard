package com.ledgerguard.outbox;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ledgerguard.shared.AuditHelper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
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
public class OutboxRelayWorker {

    static final int MAX_ATTEMPTS = 5;
    private static final int MAX_ERROR_LENGTH = 2000;

    private final OutboxEventRepository outboxEventRepository;
    private final OutboxTransport outboxTransport;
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
                if (event.getPayload() == null || event.getPayload().isNull()) {
                    throw new IllegalStateException("Outbox event payload is null or empty");
                }
                String payloadJson = objectMapper.writeValueAsString(event.getPayload());
                outboxTransport.publish(new OutboxEventEnvelope(
                        event.getId(),
                        event.getAggregateType(),
                        event.getAggregateId(),
                        event.getEventType(),
                        event.getCreatedAt(),
                        payloadJson
                ));
                event.setStatus(OutboxStatus.PUBLISHED);
                event.setLastError(null);
            } catch (Exception ex) {
                int attempts = event.getRetryCount() + 1;
                event.setRetryCount(attempts);
                event.setLastError(truncateError(ex));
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

    private static String truncateError(Exception ex) {
        StringBuilder sb = new StringBuilder(ex.getClass().getSimpleName());
        if (ex.getMessage() != null && !ex.getMessage().isBlank()) {
            sb.append(": ").append(ex.getMessage());
        }
        Throwable cause = ex.getCause();
        while (cause != null && cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        if (cause != null) {
            sb.append(" [cause: ").append(cause.getClass().getSimpleName());
            if (cause.getMessage() != null && !cause.getMessage().isBlank()) {
                sb.append(": ").append(cause.getMessage());
            }
            sb.append("]");
        }
        String raw = sb.toString().replace("\u0000", "");
        return raw.length() <= MAX_ERROR_LENGTH ? raw : raw.substring(0, MAX_ERROR_LENGTH);
    }

    @Configuration
    @EnableScheduling
    @ConditionalOnProperty(
            name = {"ledgerguard.outbox.enabled", "ledgerguard.outbox.scheduling-enabled"},
            havingValue = "true",
            matchIfMissing = true)
    static class OutboxSchedulingConfig {
    }
}
