package com.ledgerguard.outbox;

import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/outbox")
@RequiredArgsConstructor
class OutboxController {

    private final OutboxDeadLetterService deadLetterService;

    @GetMapping("/dead-letters")
    List<OutboxDeadLetterResponse> listDeadLetters() {
        return deadLetterService.listDeadLetters();
    }

    @PostMapping("/dead-letters/{eventId}/replay")
    ResponseEntity<OutboxDeadLetterResponse> replayDeadLetter(@PathVariable UUID eventId) {
        return ResponseEntity.ok(deadLetterService.replayDeadLetter(eventId));
    }
}
