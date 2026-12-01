package com.ledgerguard.shared;

import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;

/**
 * Resolves audit metadata (acting principal and UTC timestamps) for ledger operations.
 */
@Component
public class AuditHelper {

    public static final String SYSTEM_ACTOR = "SYSTEM";

    private final Clock clock = Clock.systemUTC();

    /**
     * Returns the authenticated principal name, or {@code SYSTEM} when invoked outside a user context.
     */
    public String currentActor() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken) {
            return SYSTEM_ACTOR;
        }
        return authentication.getName();
    }

    /**
     * Returns the current UTC instant.
     */
    public Instant now() {
        return Instant.now(clock);
    }
}
