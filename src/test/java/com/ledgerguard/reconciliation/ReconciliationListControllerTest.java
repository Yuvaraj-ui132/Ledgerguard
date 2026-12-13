package com.ledgerguard.reconciliation;

import tools.jackson.databind.ObjectMapper;
import com.ledgerguard.ledger.LedgerFacade;
import com.ledgerguard.outbox.OutboxPublisher;
import com.ledgerguard.shared.AuditHelper;
import com.ledgerguard.shared.GlobalExceptionHandler;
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
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class ReconciliationListControllerTest {

    @Test
    void delegatesBatchAndBreakListingWithOptionalFiltersAndPagination() throws Exception {
        ReconciliationFacade facade = mock(ReconciliationFacade.class);
        UUID batchId = UUID.randomUUID();
        UUID breakId = UUID.randomUUID();

        SettlementBatchResponse batchResponse = new SettlementBatchResponse(
                batchId,
                "BATCH-RZP-01",
                "RAZORPAY_SETTLEMENT",
                "a".repeat(64),
                BatchStatus.COMPLETED,
                3,
                1,
                1,
                0,
                1,
                "ops.alice",
                Instant.now(),
                Instant.now()
        );
        ReconciliationBreakView breakView = new ReconciliationBreakView(
                breakId,
                batchId,
                UUID.randomUUID(),
                "RAZORPAY_SETTLEMENT",
                "RZP_TXN_902",
                24_410L,
                590L,
                "INR",
                Instant.now(),
                "RAZORPAY MDR DEDUCTION",
                UUID.randomUUID(),
                BreakReason.AMOUNT_MISMATCH_BEYOND_TOLERANCE,
                -590L,
                BreakStatus.OPEN,
                Instant.now(),
                null
        );

        when(facade.listBatches(0, 25))
                .thenReturn(new PageImpl<>(List.of(batchResponse), PageRequest.of(0, 25), 1));
        when(facade.listBreaks(null, null, 0, 50))
                .thenReturn(new PageImpl<>(List.of(breakView), PageRequest.of(0, 50), 1));
        when(facade.listBreaks(batchId, "OPEN", 1, 20))
                .thenReturn(new PageImpl<>(List.of(breakView), PageRequest.of(1, 20), 1));
        when(facade.listBreaks(null, "INVALID_STATUS", 0, 50))
                .thenThrow(new IllegalArgumentException("Invalid reconciliation break status: INVALID_STATUS"));
        ReconciliationBreakView dismissedView = new ReconciliationBreakView(
                breakId, batchId, UUID.randomUUID(), "RAZORPAY_SETTLEMENT", "RZP_DUP_01",
                25_000L, 0L, "INR", Instant.now(), "DUP", null, BreakReason.DUPLICATE_SETTLEMENT,
                25_000L, BreakStatus.DISMISSED, Instant.now(), Instant.now());
        when(facade.dismissDuplicateBreak(breakId)).thenReturn(dismissedView);

        MockMvc mockMvc = MockMvcBuilders
                .standaloneSetup(new ReconciliationController(facade, new AuditHelper()))
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();

        mockMvc.perform(get("/api/v1/reconciliation/batches"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].batchReference").value("BATCH-RZP-01"))
                .andExpect(jsonPath("$.content[0].breakCount").value(1));

        mockMvc.perform(get("/api/v1/reconciliation/breaks"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].externalReference").value("RZP_TXN_902"));

        mockMvc.perform(get("/api/v1/reconciliation/breaks")
                        .param("batchId", batchId.toString())
                        .param("status", "OPEN")
                        .param("page", "1")
                        .param("size", "20"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content[0].id").value(breakId.toString()));

        mockMvc.perform(get("/api/v1/reconciliation/breaks")
                        .param("status", "INVALID_STATUS"))
                .andExpect(status().isBadRequest());

        mockMvc.perform(post("/api/v1/reconciliation/breaks/{breakId}/dismiss-duplicate", breakId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DISMISSED"))
                .andExpect(jsonPath("$.breakReason").value("DUPLICATE_SETTLEMENT"));

        verify(facade).listBatches(0, 25);
        verify(facade).listBreaks(null, null, 0, 50);
        verify(facade).listBreaks(batchId, "OPEN", 1, 20);
        verify(facade).dismissDuplicateBreak(breakId);
    }

    @Test
    void clampsBoundsSortsDescendingAndRoutesFilterQueriesCleanly() {
        SettlementBatchRepository batchRepo = mock(SettlementBatchRepository.class);
        SettlementItemRepository itemRepo = mock(SettlementItemRepository.class);
        ReconciliationBreakRepository breakRepo = mock(ReconciliationBreakRepository.class);

        ReconciliationEngineService service = new ReconciliationEngineService(
                batchRepo,
                itemRepo,
                breakRepo,
                new SettlementCsvParser(),
                mock(LedgerFacade.class),
                mock(OutboxPublisher.class),
                new AuditHelper(),
                new ObjectMapper(),
                new ReconciliationProperties()
        );

        UUID batchId = UUID.randomUUID();
        UUID itemId = UUID.randomUUID();
        UUID breakId = UUID.randomUUID();

        SettlementBatchEntity batch = new SettlementBatchEntity(
                "BATCH-1", "RAZORPAY_SETTLEMENT", "b".repeat(64), 1, "ops.alice", Instant.now());
        ReflectionTestUtils.setField(batch, "id", batchId);

        SettlementItemEntity item = new SettlementItemEntity(
                batchId, 1, "RZP_TXN_999", 15_000L, 0L, "INR", Instant.now(), "UNMATCHED RZP");
        ReflectionTestUtils.setField(item, "id", itemId);

        ReconciliationBreakEntity brk = new ReconciliationBreakEntity(
                batchId, itemId, null, BreakReason.MISSING_INTERNAL_ENTRY, 15_000L, Instant.now());
        ReflectionTestUtils.setField(brk, "id", breakId);

        when(batchRepo.findAll(any(Pageable.class))).thenReturn(new PageImpl<>(List.of(batch)));
        when(breakRepo.findAll(any(Pageable.class))).thenReturn(new PageImpl<>(List.of(brk)));
        when(breakRepo.findByBatchId(eq(batchId), any(Pageable.class))).thenReturn(new PageImpl<>(List.of(brk)));
        when(breakRepo.findByStatus(eq(BreakStatus.OPEN), any(Pageable.class))).thenReturn(new PageImpl<>(List.of(brk)));
        when(breakRepo.findByBatchIdAndStatus(eq(batchId), eq(BreakStatus.OPEN), any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(brk)));
        when(itemRepo.findByIdIn(Set.of(itemId))).thenReturn(List.of(item));
        when(batchRepo.findAllById(Set.of(batchId))).thenReturn(List.of(batch));

        Page<SettlementBatchResponse> batches = service.listBatches(-3, 0);
        assertThat(batches.getContent()).hasSize(1);
        assertThat(batches.getContent().get(0).sourceProvider()).isEqualTo("RAZORPAY_SETTLEMENT");

        Page<ReconciliationBreakView> unfiltered = service.listBreaks(null, null, 2, 500);
        Page<ReconciliationBreakView> byBatch = service.listBreaks(batchId, null, 0, 25);
        Page<ReconciliationBreakView> byStatus = service.listBreaks(null, "open", 0, 25);
        Page<ReconciliationBreakView> byBoth = service.listBreaks(batchId, "OPEN", 0, 25);

        assertThat(unfiltered.getContent()).hasSize(1);
        assertThat(byBatch.getContent()).hasSize(1);
        assertThat(byStatus.getContent()).hasSize(1);
        assertThat(byBoth.getContent().get(0).sourceProvider()).isEqualTo("RAZORPAY_SETTLEMENT");

        ArgumentCaptor<Pageable> batchPageable = ArgumentCaptor.forClass(Pageable.class);
        verify(batchRepo).findAll(batchPageable.capture());
        assertThat(batchPageable.getValue().getPageNumber()).isEqualTo(0);
        assertThat(batchPageable.getValue().getPageSize()).isEqualTo(1);
        assertThat(batchPageable.getValue().getSort()).isEqualTo(Sort.by(Sort.Direction.DESC, "createdAt"));

        ArgumentCaptor<Pageable> breakPageable = ArgumentCaptor.forClass(Pageable.class);
        verify(breakRepo, times(1)).findAll(breakPageable.capture());
        assertThat(breakPageable.getValue().getPageNumber()).isEqualTo(2);
        assertThat(breakPageable.getValue().getPageSize()).isEqualTo(100);
        assertThat(breakPageable.getValue().getSort()).isEqualTo(Sort.by(Sort.Direction.DESC, "createdAt"));

        assertThatThrownBy(() -> service.listBreaks(null, "BOGUS", 0, 25))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
