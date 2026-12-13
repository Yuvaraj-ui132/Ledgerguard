package com.ledgerguard.outbox;

import tools.jackson.databind.ObjectMapper;
import com.ledgerguard.audit.AuditRecorder;
import com.ledgerguard.shared.AuditHelper;
import com.ledgerguard.shared.LedgerGuardMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OutboxReplayAndRelayTest {

    @Test
    void replayDeadLetterSchedulesEventInPastForImmediateRelayWithoutClockSkew() {
        OutboxEventRepository repository = mock(OutboxEventRepository.class);
        AuditRecorder auditRecorder = mock(AuditRecorder.class);
        OutboxDeadLetterService service = new OutboxDeadLetterService(
                repository,
                auditRecorder,
                new LedgerGuardMetrics(new SimpleMeterRegistry())
        );

        ObjectMapper objectMapper = new ObjectMapper();
        UUID eventId = UUID.randomUUID();
        OutboxEventEntity deadLetter = new OutboxEventEntity(
                "JOURNAL_ENTRY",
                UUID.randomUUID(),
                "JournalEntryPosted",
                objectMapper.createObjectNode().put("ok", true),
                Instant.now().minusSeconds(60)
        );
        ReflectionTestUtils.setField(deadLetter, "id", eventId);
        deadLetter.setStatus(OutboxStatus.DEAD_LETTER);
        deadLetter.setRetryCount(5);
        deadLetter.setLastError("Simulated outage");

        when(repository.findById(eventId)).thenReturn(Optional.of(deadLetter));
        when(repository.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));

        Instant beforeReplay = Instant.now();
        OutboxDeadLetterResponse response = service.replayDeadLetter(eventId);

        assertThat(response.status()).isEqualTo(OutboxStatus.PENDING.name());
        assertThat(response.retryCount()).isZero();
        assertThat(response.lastError()).isNull();
        // Immediate replay must tolerate sub-second DB/JVM clock skew
        assertThat(deadLetter.getNextAttemptAt()).isBeforeOrEqualTo(beforeReplay.minusMillis(500));
    }

    @Test
    void relayPendingEventsQueriesWithJvmTimestampAndPublishesEligibleEvents() {
        OutboxEventRepository repository = mock(OutboxEventRepository.class);
        OutboxTransport transport = mock(OutboxTransport.class);
        ObjectMapper objectMapper = new ObjectMapper();
        AuditHelper auditHelper = mock(AuditHelper.class);

        Instant fixedNow = Instant.parse("2026-12-13T12:00:00Z");
        when(auditHelper.now()).thenReturn(fixedNow);

        OutboxEventEntity pending = new OutboxEventEntity(
                "JOURNAL_ENTRY",
                UUID.randomUUID(),
                "JournalEntryPosted",
                objectMapper.createObjectNode().put("id", 1),
                fixedNow
        );
        ReflectionTestUtils.setField(pending, "id", UUID.randomUUID());

        when(repository.findPendingBatchForUpdate(fixedNow)).thenReturn(List.of(pending));
        when(repository.saveAll(anyList())).thenAnswer(inv -> inv.getArgument(0));

        OutboxRelayWorker worker = new OutboxRelayWorker(repository, transport, objectMapper, auditHelper);
        worker.relayPendingEvents();

        verify(repository).findPendingBatchForUpdate(fixedNow);
        verify(transport).publish(any(OutboxEventEnvelope.class));
        assertThat(pending.getStatus()).isEqualTo(OutboxStatus.PUBLISHED);
    }
}
