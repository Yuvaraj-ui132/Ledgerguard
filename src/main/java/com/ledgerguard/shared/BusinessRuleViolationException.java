package com.ledgerguard.shared;

/**
 * Thrown when a semantically valid request violates a domain invariant (mapped to HTTP 422).
 */
public class BusinessRuleViolationException extends RuntimeException {

    public BusinessRuleViolationException(String message) {
        super(message);
    }
}
