package com.ledgerguard.outbox;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Triggers periodic {@link OutboxRelayWorker} polling when outbox scheduling is enabled.
 */
@Component
@EnableScheduling
@ConditionalOnProperty(
        name = {"ledgerguard.outbox.enabled", "ledgerguard.outbox.scheduling-enabled"},
        havingValue = "true",
        matchIfMissing = true)
@RequiredArgsConstructor
class OutboxRelayScheduler {

    private final OutboxRelayWorker outboxRelayWorker;

    @Scheduled(fixedDelayString = "${ledgerguard.outbox.poll-ms:500}")
    public void poll() {
        outboxRelayWorker.relayPendingEvents();
    }
}
