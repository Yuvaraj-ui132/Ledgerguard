package com.ledgerguard.outbox;

import com.ledgerguard.audit.AuditRecorder;
import com.ledgerguard.shared.ConflictException;
import com.ledgerguard.shared.LedgerGuardMetrics;
import com.ledgerguard.shared.ResourceNotFoundException;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
class OutboxDeadLetterService {

    private final OutboxEventRepository outboxEventRepository;
    private final AuditRecorder auditRecorder;
    private final LedgerGuardMetrics metrics;

    @Transactional(readOnly = true)
    public List<OutboxDeadLetterResponse> listDeadLetters() {
        return outboxEventRepository.findAllByStatusOrderByCreatedAtDesc(OutboxStatus.DEAD_LETTER)
                .stream()
                .map(OutboxDeadLetterResponse::from)
                .toList();
    }

    @Transactional
    public OutboxDeadLetterResponse replayDeadLetter(UUID eventId) {
        OutboxEventEntity event = outboxEventRepository.findById(eventId)
                .orElseThrow(() -> new ResourceNotFoundException("Outbox event not found: " + eventId));

        if (event.getStatus() != OutboxStatus.DEAD_LETTER) {
            throw new ConflictException(
                    "Outbox event " + eventId + " is not in DEAD_LETTER state (current: " + event.getStatus() + ")");
        }

        event.setStatus(OutboxStatus.PENDING);
        event.setRetryCount(0);
        event.setLastError(null);
        event.setNextAttemptAt(Instant.now().minusSeconds(1));

        OutboxEventEntity saved = outboxEventRepository.saveAndFlush(event);
        OutboxDeadLetterResponse response = OutboxDeadLetterResponse.from(saved);
        auditRecorder.recordEvent("OUTBOX_DEAD_LETTER_REPLAYED", "OUTBOX_EVENT", saved.getId(), response);
        if (metrics != null) {
            metrics.recordOutboxDlqReplay();
        }
        return response;
    }
}
