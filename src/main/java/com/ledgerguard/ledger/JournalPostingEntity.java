package com.ledgerguard.ledger;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "journal_postings")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
class JournalPostingEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "journal_entry_id", nullable = false, updatable = false)
    private UUID journalEntryId;

    @Column(name = "account_id", nullable = false, updatable = false)
    private UUID accountId;

    @Enumerated(EnumType.STRING)
    @Column(name = "direction", nullable = false, updatable = false, length = 6)
    private PostingDirection direction;

    @Column(name = "amount_paise", nullable = false, updatable = false)
    private long amountPaise;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(name = "currency", nullable = false, updatable = false, length = 3)
    private String currency;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    JournalPostingEntity(
            UUID journalEntryId,
            UUID accountId,
            PostingDirection direction,
            long amountPaise,
            Instant createdAt) {
        this(journalEntryId, accountId, direction, amountPaise, "INR", createdAt);
    }

    JournalPostingEntity(
            UUID journalEntryId,
            UUID accountId,
            PostingDirection direction,
            long amountPaise,
            String currency,
            Instant createdAt) {
        this.journalEntryId = journalEntryId;
        this.accountId = accountId;
        this.direction = direction;
        this.amountPaise = amountPaise;
        this.currency = currency;
        this.createdAt = createdAt;
    }
}
