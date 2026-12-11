package com.ledgerguard.triage;

import org.springframework.stereotype.Component;

import java.util.regex.Pattern;

/**
 * Redacts sensitive PII (emails, phone numbers, PAN, and long card/account numbers)
 * before sending settlement narrations or ledger descriptions to external LLM providers.
 */
@Component
class PiiRedactor {

    private static final Pattern EMAIL_PATTERN =
            Pattern.compile("[a-zA-Z0-9._%+-]+@[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}");
    private static final Pattern PAN_PATTERN =
            Pattern.compile("\\b[A-Z]{5}[0-9]{4}[A-Z]\\b");
    private static final Pattern PHONE_PATTERN =
            Pattern.compile("(?:\\+91[-\\s]?[6-9]\\d{4}[-\\s]?\\d{5}|\\b[6-9]\\d{4}[-\\s]\\d{5}\\b)");
    private static final Pattern FORMATTED_CARD_PATTERN =
            Pattern.compile("(?:\\b\\d{4}[-\\s]){3}\\d{4}\\b");
    private static final Pattern LONG_DIGITS_PATTERN =
            Pattern.compile("\\b\\d{10,16}\\b");

    String redact(String text) {
        if (text == null || text.isBlank()) {
            return text;
        }
        String sanitized = EMAIL_PATTERN.matcher(text).replaceAll("[REDACTED_EMAIL]");
        sanitized = PAN_PATTERN.matcher(sanitized).replaceAll("[REDACTED_PAN]");
        sanitized = PHONE_PATTERN.matcher(sanitized).replaceAll("[REDACTED_PHONE]");
        sanitized = FORMATTED_CARD_PATTERN.matcher(sanitized).replaceAll("[REDACTED_NUMBER]");
        sanitized = LONG_DIGITS_PATTERN.matcher(sanitized).replaceAll("[REDACTED_NUMBER]");
        return sanitized;
    }
}
