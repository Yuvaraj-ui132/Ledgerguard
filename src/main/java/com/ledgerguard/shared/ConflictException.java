package com.ledgerguard.shared;

/**
 * Thrown when an operation conflicts with existing state or idempotency records (mapped to HTTP 409).
 */
public class ConflictException extends RuntimeException {

    public ConflictException(String message) {
        super(message);
    }
}
