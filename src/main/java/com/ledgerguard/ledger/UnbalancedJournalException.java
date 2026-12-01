package com.ledgerguard.ledger;

import com.ledgerguard.shared.BusinessRuleViolationException;

/**
 * Thrown when a journal entry violates the double-entry zero-sum invariant.
 */
public class UnbalancedJournalException extends BusinessRuleViolationException {

    public UnbalancedJournalException(String message) {
        super(message);
    }
}
