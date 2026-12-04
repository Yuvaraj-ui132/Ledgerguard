package com.ledgerguard.ledger;

import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/journals")
@RequiredArgsConstructor
class JournalController {

    private final LedgerFacade ledgerFacade;

    @GetMapping
    ResponseEntity<Page<JournalEntryView>> listRecentJournals(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size) {
        return ResponseEntity.ok(ledgerFacade.listRecentJournals(page, size));
    }
}
