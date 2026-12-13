package com.ledgerguard.reconciliation;

import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

@Component
class SettlementCsvParser {

    static final int MAX_BATCH_ROWS = 5_000;
    static final int MAX_NARRATION_LENGTH = 2_000;

    private static final List<String> REQUIRED_HEADERS = List.of(
            "external_reference",
            "settled_amount_paise",
            "reported_fee_paise",
            "currency",
            "settled_at",
            "raw_narration"
    );

    List<SettlementBatchItemInput> parse(byte[] csvBytes) {
        if (csvBytes == null || csvBytes.length == 0) {
            throw new IllegalArgumentException("Settlement CSV file must not be empty");
        }

        String content = new String(csvBytes, StandardCharsets.UTF_8);
        if (content.startsWith("\uFEFF")) {
            content = content.substring(1);
        }

        List<List<String>> rows = parseCsvRows(content);
        if (rows.size() < 2) {
            throw new IllegalArgumentException("Settlement CSV must contain a header row and at least one data row");
        }
        int dataRowCount = rows.size() - 1;
        if (dataRowCount > MAX_BATCH_ROWS) {
            throw new IllegalArgumentException(
                    "Settlement CSV exceeds maximum allowed rows (" + MAX_BATCH_ROWS + "): " + dataRowCount);
        }

        Map<String, Integer> headerIndex = mapHeaders(rows.get(0));
        List<SettlementBatchItemInput> items = new ArrayList<>(dataRowCount);
        Set<String> seenExternalRefs = new HashSet<>(dataRowCount);

        for (int i = 1; i < rows.size(); i++) {
            List<String> cols = rows.get(i);
            int rowNum = i + 1;
            if (cols.size() < headerIndex.size()) {
                throw new IllegalArgumentException("CSV row " + rowNum + " has fewer columns than header");
            }

            String externalRef = requireSafeNonBlank(cols.get(headerIndex.get("external_reference")), "external_reference", rowNum);
            String normalizedExternalRef = externalRef.toLowerCase(Locale.ROOT);
            if (!seenExternalRefs.add(normalizedExternalRef)) {
                throw new IllegalArgumentException(
                        "CSV row " + rowNum + " duplicate external_reference in batch: " + externalRef);
            }

            long settledAmountPaise = parseLong(cols.get(headerIndex.get("settled_amount_paise")), "settled_amount_paise", rowNum);
            if (settledAmountPaise <= 0) {
                throw new IllegalArgumentException(
                        "CSV row " + rowNum + " settled_amount_paise must be positive: " + settledAmountPaise);
            }
            String feeRaw = cols.get(headerIndex.get("reported_fee_paise")).trim();
            long reportedFeePaise = feeRaw.isEmpty() ? 0L : parseLong(feeRaw, "reported_fee_paise", rowNum);
            if (reportedFeePaise < 0) {
                throw new IllegalArgumentException(
                        "CSV row " + rowNum + " reported_fee_paise must not be negative: " + reportedFeePaise);
            }
            String rawCurrencyCell = cols.get(headerIndex.get("currency"));
            rejectFormulaInjection(rawCurrencyCell, "currency", rowNum);
            String currencyRaw = rawCurrencyCell.trim();
            String currency = currencyRaw.isEmpty() ? "INR" : currencyRaw.toUpperCase(Locale.ROOT);
            if (currency.length() != 3) {
                throw new IllegalArgumentException("CSV row " + rowNum + " invalid currency: " + currency);
            }
            Instant settledAt = parseInstant(cols.get(headerIndex.get("settled_at")), rowNum);
            String rawNarration = requireSafeNonBlank(cols.get(headerIndex.get("raw_narration")), "raw_narration", rowNum);
            if (rawNarration.length() > MAX_NARRATION_LENGTH) {
                throw new IllegalArgumentException(
                        "CSV row " + rowNum + " raw_narration exceeds maximum length (" + MAX_NARRATION_LENGTH + ")");
            }

            items.add(new SettlementBatchItemInput(
                    externalRef,
                    settledAmountPaise,
                    reportedFeePaise,
                    currency,
                    settledAt,
                    rawNarration
            ));
        }
        return items;
    }

    private Map<String, Integer> mapHeaders(List<String> headerCols) {
        Map<String, Integer> indexMap = new HashMap<>();
        for (int i = 0; i < headerCols.size(); i++) {
            String normalized = headerCols.get(i).trim().toLowerCase(Locale.ROOT);
            if (indexMap.containsKey(normalized)) {
                throw new IllegalArgumentException("Duplicate CSV header column: " + normalized);
            }
            indexMap.put(normalized, i);
        }
        for (String required : REQUIRED_HEADERS) {
            if (!indexMap.containsKey(required)) {
                throw new IllegalArgumentException("Missing required CSV header column: " + required);
            }
        }
        return indexMap;
    }

    private List<List<String>> parseCsvRows(String content) {
        List<List<String>> rows = new ArrayList<>();
        List<String> currentRow = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        boolean inQuotes = false;

        for (int i = 0; i < content.length(); i++) {
            char c = content.charAt(i);
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < content.length() && content.charAt(i + 1) == '"') {
                        field.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    field.append(c);
                }
            } else {
                if (c == '"') {
                    inQuotes = true;
                } else if (c == ',') {
                    currentRow.add(field.toString());
                    field.setLength(0);
                } else if (c == '\r') {
                    // Handle CRLF cleanly by skipping \r and letting \n terminate the row
                } else if (c == '\n') {
                    currentRow.add(field.toString());
                    field.setLength(0);
                    if (!isBlankRow(currentRow)) {
                        rows.add(currentRow);
                        if (rows.size() > MAX_BATCH_ROWS + 1) {
                            throw new IllegalArgumentException(
                                    "Settlement CSV exceeds maximum allowed rows (" + MAX_BATCH_ROWS + ")");
                        }
                    }
                    currentRow = new ArrayList<>();
                } else {
                    field.append(c);
                }
            }
        }

        if (inQuotes) {
            throw new IllegalArgumentException("Malformed CSV: unclosed quoted field");
        }

        if (field.length() > 0 || !currentRow.isEmpty()) {
            currentRow.add(field.toString());
            if (!isBlankRow(currentRow)) {
                rows.add(currentRow);
                if (rows.size() > MAX_BATCH_ROWS + 1) {
                    throw new IllegalArgumentException(
                            "Settlement CSV exceeds maximum allowed rows (" + MAX_BATCH_ROWS + ")");
                }
            }
        }
        return rows;
    }

    private boolean isBlankRow(List<String> row) {
        return row.size() == 1 && row.get(0).isBlank();
    }

    private String requireSafeNonBlank(String value, String fieldName, int rowNum) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("CSV row " + rowNum + " missing value for " + fieldName);
        }
        rejectFormulaInjection(value, fieldName, rowNum);
        return value.trim();
    }

    private void rejectFormulaInjection(String rawValue, String fieldName, int rowNum) {
        if (rawValue == null || rawValue.isEmpty()) {
            return;
        }
        char rawFirst = rawValue.charAt(0);
        String trimmed = rawValue.trim();
        char trimmedFirst = trimmed.isEmpty() ? rawFirst : trimmed.charAt(0);
        if (isFormulaPrefix(rawFirst) || isFormulaPrefix(trimmedFirst)) {
            throw new IllegalArgumentException(
                    "CSV row " + rowNum + " disallowed spreadsheet formula prefix in " + fieldName);
        }
    }

    private static boolean isFormulaPrefix(char ch) {
        return ch == '=' || ch == '+' || ch == '@' || ch == '\t' || ch == '\r';
    }

    private long parseLong(String value, String fieldName, int rowNum) {
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("CSV row " + rowNum + " invalid integer for " + fieldName + ": " + value);
        }
    }

    private Instant parseInstant(String value, int rowNum) {
        String trimmed = requireSafeNonBlank(value, "settled_at", rowNum);
        try {
            return java.time.OffsetDateTime.parse(trimmed).toInstant();
        } catch (DateTimeParseException ex) {
            try {
                return Instant.parse(trimmed);
            } catch (DateTimeParseException ex2) {
                throw new IllegalArgumentException("CSV row " + rowNum + " invalid ISO-8601 timestamp: " + trimmed);
            }
        }
    }
}
