package com.ledgerguard.triage;

import java.util.Optional;
import java.util.UUID;

/**
 * Public module API for guardrailed AI break triage.
 */
public interface TriageFacade {

    BreakTriageProposalView triageBreak(UUID breakId);

    Optional<BreakTriageProposalView> findProposalById(UUID proposalId);
}
