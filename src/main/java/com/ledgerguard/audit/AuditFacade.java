package com.ledgerguard.audit;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;

/**
 * Public query and cryptographic integrity verification API for the audit chain.
 */
public interface AuditFacade {

    Page<AuditChainEventView> listEvents(Pageable pageable);

    AuditIntegrityReport verifyIntegrity();

    AuditSummaryResponse getSummary();
}
