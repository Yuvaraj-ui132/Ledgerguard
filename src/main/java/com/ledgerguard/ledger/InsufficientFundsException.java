package com.ledgerguard.ledger;

import com.ledgerguard.shared.BusinessRuleViolationException;

/**
 * Thrown when a debit/credit would drive a non-overdraft ASSET account negative.
 */
public class InsufficientFundsException extends BusinessRuleViolationException {

    public InsufficientFundsException(String message) {
        super(message);
    }
}
