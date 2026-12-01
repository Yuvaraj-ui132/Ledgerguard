package com.ledgerguard.shared;

/**
 * Thrown when a requested domain resource cannot be found (mapped to HTTP 404).
 */
public class ResourceNotFoundException extends RuntimeException {

    public ResourceNotFoundException(String message) {
        super(message);
    }
}
