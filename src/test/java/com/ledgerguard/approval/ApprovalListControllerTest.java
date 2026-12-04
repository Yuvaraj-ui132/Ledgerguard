package com.ledgerguard.approval;

import com.ledgerguard.audit.AuditRecorder;
import com.ledgerguard.ledger.LedgerFacade;
import com.ledgerguard.outbox.OutboxPublisher;
import com.ledgerguard.reconciliation.ReconciliationFacade;
import com.ledgerguard.shared.AuditHelper;
import com.ledgerguard.shared.GlobalExceptionHandler;
import com.ledgerguard.triage.BreakMemoryRecorder;
import com.ledgerguard.triage.TriageFacade;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ApprovalListControllerTest {

    @Test
    void delegatesStatusFilterPaginationAndRejectsInvalidStatus() throws Exception {
        ApprovalFacade approvalFacade = mock(ApprovalFacade.class);
        UUID approvalId = UUID.randomUUID();
        UUID proposalId = UUID.randomUUID();
        UUID breakId = UUID.randomUUID();

        AdjustmentApprovalView view = new AdjustmentApprovalView(
                approvalId,
                proposalId,
                breakId,
                "ops.alice",
                "Verified gateway invoice",
                null,
                null,
                ApprovalStatus.PENDING_CHECKER,
                null,
                Instant.now(),
                null
        );

        when(approvalFacade.listApprovals(null, 0, 25))
                .thenReturn(new PageImpl<>(List.of(view), PageRequest.of(0, 25), 1));
        when(approvalFacade.listApprovals("PENDING_CHECKER", 1, 15))
                .thenReturn(new PageImpl<>(List.of(view), PageRequest.of(1, 15), 1));
        when(approvalFacade.listApprovals("BOGUS_STATUS", 0, 25))
                .thenThrow(new IllegalArgumentException("Invalid approval status: BOGUS_STATUS"));

        MockMvc mockMvc = MockMvcBuilders
                .standaloneSetup(new ApprovalController(approvalFacade))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        mockMvc.perform(get("/api/v1/approvals"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].id").value(approvalId.toString()))
                .andExpect(jsonPath("$.content[0].status").value("PENDING_CHECKER"));

        mockMvc.perform(get("/api/v1/approvals")
                        .param("status", "PENDING_CHECKER")
                        .param("page", "1")
                        .param("size", "15"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].makerUserId").value("ops.alice"));

        mockMvc.perform(get("/api/v1/approvals")
                        .param("status", "BOGUS_STATUS"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400));

        verify(approvalFacade).listApprovals(null, 0, 25);
        verify(approvalFacade).listApprovals("PENDING_CHECKER", 1, 15);
    }

    @Test
    void clampsBoundsSortsDescendingAndParsesStatusCaseInsensitively() {
        AdjustmentApprovalRepository approvalRepository = mock(AdjustmentApprovalRepository.class);
        ApprovalService service = new ApprovalService(
                approvalRepository,
                mock(TriageFacade.class),
                mock(BreakMemoryRecorder.class),
                mock(ReconciliationFacade.class),
                mock(LedgerFacade.class),
                mock(OutboxPublisher.class),
                mock(AuditRecorder.class),
                new AuditHelper()
        );

        UUID approvalId = UUID.randomUUID();
        AdjustmentApprovalEntity entity = new AdjustmentApprovalEntity(
                UUID.randomUUID(),
                UUID.randomUUID(),
                "ops.alice",
                "Verified fee memo",
                Instant.now()
        );
        ReflectionTestUtils.setField(entity, "id", approvalId);

        when(approvalRepository.findAll(any(Pageable.class))).thenReturn(new PageImpl<>(List.of(entity)));
        when(approvalRepository.findByStatus(eq(ApprovalStatus.PENDING_CHECKER), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(entity)));

        Page<AdjustmentApprovalView> unfilteredMin = service.listApprovals(null, -4, 0);
        Page<AdjustmentApprovalView> filteredMax = service.listApprovals("pending_checker", 2, 500);

        assertThat(unfilteredMin.getContent()).hasSize(1);
        assertThat(unfilteredMin.getContent().get(0).id()).isEqualTo(approvalId);
        assertThat(filteredMax.getContent()).hasSize(1);
        assertThat(filteredMax.getContent().get(0).status()).isEqualTo(ApprovalStatus.PENDING_CHECKER);

        ArgumentCaptor<Pageable> unfilteredPageable = ArgumentCaptor.forClass(Pageable.class);
        verify(approvalRepository).findAll(unfilteredPageable.capture());
        assertThat(unfilteredPageable.getValue().getPageNumber()).isEqualTo(0);
        assertThat(unfilteredPageable.getValue().getPageSize()).isEqualTo(1);
        assertThat(unfilteredPageable.getValue().getSort()).isEqualTo(Sort.by(Sort.Direction.DESC, "createdAt"));

        ArgumentCaptor<Pageable> filteredPageable = ArgumentCaptor.forClass(Pageable.class);
        verify(approvalRepository).findByStatus(eq(ApprovalStatus.PENDING_CHECKER), filteredPageable.capture());
        assertThat(filteredPageable.getValue().getPageNumber()).isEqualTo(2);
        assertThat(filteredPageable.getValue().getPageSize()).isEqualTo(100);
        assertThat(filteredPageable.getValue().getSort()).isEqualTo(Sort.by(Sort.Direction.DESC, "createdAt"));

        assertThatThrownBy(() -> service.listApprovals("UNKNOWN", 0, 25))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
