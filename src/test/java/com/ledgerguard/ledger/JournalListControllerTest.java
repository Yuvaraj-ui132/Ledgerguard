package com.ledgerguard.ledger;

import com.ledgerguard.audit.AuditRecorder;
import com.ledgerguard.outbox.OutboxPublisher;
import com.ledgerguard.shared.AuditHelper;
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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class JournalListControllerTest {

    @Test
    void delegatesPaginationParametersAndReturnsJournalEntryPageWithPostings() throws Exception {
        LedgerFacade ledgerFacade = mock(LedgerFacade.class);
        UUID entryId = UUID.randomUUID();
        UUID debitAcc = UUID.randomUUID();
        UUID creditAcc = UUID.randomUUID();

        JournalEntryView view = new JournalEntryView(
                entryId,
                "RZP_TXN_901",
                "Demo payment capture",
                EntryType.PAYMENT,
                10_000L,
                Instant.now(),
                List.of(
                        new PostingSummary(UUID.randomUUID(), debitAcc, PostingDirection.DEBIT, 10_000L),
                        new PostingSummary(UUID.randomUUID(), creditAcc, PostingDirection.CREDIT, 10_000L)
                )
        );
        when(ledgerFacade.listRecentJournals(0, 25))
                .thenReturn(new PageImpl<>(List.of(view), PageRequest.of(0, 25), 1));
        when(ledgerFacade.listRecentJournals(1, 10))
                .thenReturn(Page.empty(PageRequest.of(1, 10)));

        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new JournalController(ledgerFacade)).build();

        mockMvc.perform(get("/api/v1/journals"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(1))
                .andExpect(jsonPath("$.content[0].referenceId").value("RZP_TXN_901"))
                .andExpect(jsonPath("$.content[0].totalAmountPaise").value(10000))
                .andExpect(jsonPath("$.content[0].postings.length()").value(2))
                .andExpect(jsonPath("$.totalElements").value(1));

        mockMvc.perform(get("/api/v1/journals")
                        .param("page", "1")
                        .param("size", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(0));

        verify(ledgerFacade).listRecentJournals(0, 25);
        verify(ledgerFacade).listRecentJournals(1, 10);
    }

    @Test
    void clampsPageAndSizeBoundsSortsDescendingAndBatchesPostings() {
        JournalEntryRepository journalRepo = mock(JournalEntryRepository.class);
        JournalPostingRepository postingRepo = mock(JournalPostingRepository.class);
        LedgerService service = new LedgerService(
                mock(AccountRepository.class),
                journalRepo,
                postingRepo,
                mock(OutboxPublisher.class),
                mock(AuditRecorder.class),
                new AuditHelper()
        );

        UUID entryId = UUID.randomUUID();
        JournalEntryEntity entry = new JournalEntryEntity(
                "PAY-100",
                "Customer capture",
                EntryType.PAYMENT,
                JournalStatus.POSTED,
                "svc.ingestion",
                Instant.now()
        );
        ReflectionTestUtils.setField(entry, "id", entryId);

        JournalPostingEntity debit = new JournalPostingEntity(
                entryId, UUID.randomUUID(), PostingDirection.DEBIT, 25_000L, Instant.now());
        JournalPostingEntity credit = new JournalPostingEntity(
                entryId, UUID.randomUUID(), PostingDirection.CREDIT, 25_000L, Instant.now());

        when(journalRepo.findAll(any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(entry)));
        when(postingRepo.findByJournalEntryIdIn(List.of(entryId)))
                .thenReturn(List.of(debit, credit));

        Page<JournalEntryView> minClamped = service.listRecentJournals(-2, 0);
        Page<JournalEntryView> maxClamped = service.listRecentJournals(4, 500);

        assertThat(minClamped.getContent()).hasSize(1);
        assertThat(minClamped.getContent().get(0).totalAmountPaise()).isEqualTo(25_000L);
        assertThat(minClamped.getContent().get(0).postings()).hasSize(2);
        assertThat(maxClamped.getContent()).hasSize(1);

        ArgumentCaptor<Pageable> pageableCaptor = ArgumentCaptor.forClass(Pageable.class);
        verify(journalRepo, times(2)).findAll(pageableCaptor.capture());
        verify(postingRepo, times(2)).findByJournalEntryIdIn(List.of(entryId));

        List<Pageable> pageables = pageableCaptor.getAllValues();
        assertThat(pageables.get(0).getPageNumber()).isEqualTo(0);
        assertThat(pageables.get(0).getPageSize()).isEqualTo(1);
        assertThat(pageables.get(0).getSort()).isEqualTo(Sort.by(Sort.Direction.DESC, "createdAt"));

        assertThat(pageables.get(1).getPageNumber()).isEqualTo(4);
        assertThat(pageables.get(1).getPageSize()).isEqualTo(100);
        assertThat(pageables.get(1).getSort()).isEqualTo(Sort.by(Sort.Direction.DESC, "createdAt"));
    }
}
