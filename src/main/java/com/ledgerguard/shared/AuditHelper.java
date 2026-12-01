package com.ledgerguard.shared;

import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Instant;
import java.util.stream.Collectors;

/**
 * Resolves audit metadata (acting principal, role, and UTC timestamps) for ledger operations.
 */
@Component
public class AuditHelper {

    public static final String SYSTEM_ACTOR = "SYSTEM";
    public static final String SYSTEM_ROLE = "ROLE_SYSTEM";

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
     * Returns a comma-separated string of granted roles for the current actor, or {@code ROLE_SYSTEM}.
     */
    public String currentActorRole() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null
                || !authentication.isAuthenticated()
                || authentication instanceof AnonymousAuthenticationToken
                || authentication.getAuthorities().isEmpty()) {
            return SYSTEM_ROLE;
        }
        return authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .sorted()
                .collect(Collectors.joining(","));
    }

    /**
     * Returns the current UTC instant.
     */
    public Instant now() {
        return Instant.now(clock);
    }
}
