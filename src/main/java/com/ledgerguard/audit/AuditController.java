package com.ledgerguard.audit;

import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.web.PageableDefault;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/audit")
@RequiredArgsConstructor
class AuditController {

    private final AuditFacade auditFacade;

    @GetMapping("/events")
    Page<AuditChainEventView> listEvents(
            @PageableDefault(size = 50, sort = "sequenceNumber", direction = Sort.Direction.ASC) Pageable pageable) {
        return auditFacade.listEvents(pageable);
    }

    @GetMapping("/verify-integrity")
    AuditIntegrityReport verifyIntegrity() {
        return auditFacade.verifyIntegrity();
    }

    @GetMapping("/summary")
    AuditSummaryResponse getSummary() {
        return auditFacade.getSummary();
    }
}
