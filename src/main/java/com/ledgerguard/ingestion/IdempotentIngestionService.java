package com.ledgerguard.ingestion;

import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import com.ledgerguard.shared.ConflictException;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.TreeMap;
import java.util.function.Supplier;

@Service
@RequiredArgsConstructor
class IdempotentIngestionService {

    private final IdempotencyKeyRepository idempotencyKeyRepository;
    private final ObjectMapper objectMapper;

    @Transactional
    public <T> ResponseEntity<JsonNode> executeIdempotent(
            String idempotencyKey,
            Object requestPayload,
            Supplier<T> action) {
        String normalizedKey = idempotencyKey.trim();
        String requestHash = sha256Hex(canonicalize(objectMapper.valueToTree(requestPayload)));

        IdempotencyKeyEntity record = acquireLockedRecord(normalizedKey, requestHash);
        if (!record.getRequestHash().trim().equals(requestHash)) {
            throw new ConflictException(
                    "Idempotency-Key '" + normalizedKey + "' was already used with a different request payload"
            );
        }

        if (record.getResponseStatus() != null) {
            return ResponseEntity
                    .status(record.getResponseStatus())
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(record.getResponseBody());
        }

        T result = action.get();
        JsonNode responseJson = objectMapper.valueToTree(result);
        record.setResponseStatus(HttpStatus.CREATED.value());
        record.setResponseBody(responseJson);
        idempotencyKeyRepository.save(record);

        return ResponseEntity
                .status(HttpStatus.CREATED)
                .contentType(MediaType.APPLICATION_JSON)
                .body(responseJson);
    }

    private IdempotencyKeyEntity acquireLockedRecord(String key, String requestHash) {
        for (int attempt = 0; attempt < 2; attempt++) {
            idempotencyKeyRepository.insertIfAbsent(key, requestHash);
            var locked = idempotencyKeyRepository.findByKeyForUpdate(key);
            if (locked.isPresent()) {
                return locked.get();
            }
        }
        throw new IllegalStateException("Failed to acquire idempotency lock for key: " + key);
    }

    private JsonNode canonicalize(JsonNode node) {
        if (node.isObject()) {
            TreeMap<String, JsonNode> sorted = new TreeMap<>();
            node.properties().forEach(entry -> sorted.put(entry.getKey(), canonicalize(entry.getValue())));
            ObjectNode result = objectMapper.createObjectNode();
            sorted.forEach(result::set);
            return result;
        }
        if (node.isArray()) {
            ArrayNode array = objectMapper.createArrayNode();
            for (JsonNode element : node) {
                array.add(canonicalize(element));
            }
            return array;
        }
        return node;
    }

    private String sha256Hex(JsonNode canonicalNode) {
        try {
            byte[] bytes = objectMapper.writeValueAsBytes(canonicalNode);
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest);
        } catch (JacksonException | NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Failed to compute canonical SHA-256 request hash", ex);
        }
    }
}
