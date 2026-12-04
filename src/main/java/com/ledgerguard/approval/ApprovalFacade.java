package com.ledgerguard.approval;

import org.springframework.data.domain.Page;

import java.util.List;
import java.util.UUID;

/**
 * Public module API for maker-checker adjustment submissions and decisions.
 */
public interface ApprovalFacade {

    AdjustmentApprovalView submitForApproval(UUID proposalId, String makerUserId, String makerComment);

    AdjustmentApprovalView decide(UUID approvalId, String checkerUserId, ApprovalDecision decision, String checkerComment);

    List<AdjustmentApprovalView> listApprovals(ApprovalStatus status);

    Page<AdjustmentApprovalView> listApprovals(String status, int page, int size);
}
