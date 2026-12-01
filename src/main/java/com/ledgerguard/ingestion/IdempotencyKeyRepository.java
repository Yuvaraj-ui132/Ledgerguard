package com.ledgerguard.ingestion;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Optional;

interface IdempotencyKeyRepository extends JpaRepository<IdempotencyKeyEntity, String> {

    @Modifying
    @Query(value = """
            INSERT INTO idempotency_keys (idempotency_key, request_hash, created_at)
            VALUES (:key, :hash, NOW())
            ON CONFLICT (idempotency_key) DO NOTHING
            """, nativeQuery = true)
    void insertIfAbsent(@Param("key") String key, @Param("hash") String hash);

    @Query(value = "SELECT * FROM idempotency_keys WHERE idempotency_key = :key FOR UPDATE", nativeQuery = true)
    Optional<IdempotencyKeyEntity> findByKeyForUpdate(@Param("key") String key);
}
