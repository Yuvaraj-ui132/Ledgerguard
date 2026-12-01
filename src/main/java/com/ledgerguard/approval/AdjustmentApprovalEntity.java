package com.ledgerguard.approval;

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
import lombok.Setter;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "adjustment_approvals")
@Getter
@Setter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
class AdjustmentApprovalEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.UUID)
    @Column(name = "id", nullable = false, updatable = false)
    private UUID id;

    @Column(name = "proposal_id", nullable = false, unique = true, updatable = false)
    private UUID proposalId;

    @Column(name = "break_id", nullable = false, updatable = false)
    private UUID breakId;

    @Column(name = "maker_user_id", nullable = false, length = 100)
    private String makerUserId;

    @Column(name = "maker_comment", columnDefinition = "text")
    private String makerComment;

    @Column(name = "checker_user_id", length = 100)
    private String checkerUserId;

    @Column(name = "checker_comment", columnDefinition = "text")
    private String checkerComment;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private ApprovalStatus status;

    @Column(name = "posted_journal_entry_id")
    private UUID postedJournalEntryId;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "decided_at")
    private Instant decidedAt;

    AdjustmentApprovalEntity(
            UUID proposalId,
            UUID breakId,
            String makerUserId,
            String makerComment,
            Instant createdAt) {
        this.proposalId = proposalId;
        this.breakId = breakId;
        this.makerUserId = makerUserId;
        this.makerComment = makerComment;
        this.status = ApprovalStatus.PENDING_CHECKER;
        this.createdAt = createdAt;
    }
}
