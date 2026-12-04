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

class AccountListControllerTest {

    @Test
    void delegatesPaginationParametersAndReturnsSortedAccountPage() throws Exception {
        LedgerFacade ledgerFacade = mock(LedgerFacade.class);
        UUID acc1 = UUID.randomUUID();
        UUID acc2 = UUID.randomUUID();
        Page<AccountView> page = new PageImpl<>(
                List.of(
                        new AccountView(acc1, "ACC-001", "Clearing Asset", AccountType.ASSET, "INR", 10_000L, false, Instant.now()),
                        new AccountView(acc2, "ACC-002", "Fee Expense", AccountType.EXPENSE, "INR", 2_500L, false, Instant.now())
                ),
                PageRequest.of(0, 50, Sort.by(Sort.Direction.ASC, "code")),
                2
        );
        when(ledgerFacade.listAccounts(0, 50)).thenReturn(page);
        when(ledgerFacade.listAccounts(2, 25)).thenReturn(Page.empty(PageRequest.of(2, 25)));

        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new AccountController(ledgerFacade)).build();

        mockMvc.perform(get("/api/v1/accounts"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(2))
                .andExpect(jsonPath("$.content[0].code").value("ACC-001"))
                .andExpect(jsonPath("$.content[1].code").value("ACC-002"))
                .andExpect(jsonPath("$.totalElements").value(2));

        mockMvc.perform(get("/api/v1/accounts")
                        .param("page", "2")
                        .param("size", "25"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.content.length()").value(0));

        verify(ledgerFacade).listAccounts(0, 50);
        verify(ledgerFacade).listAccounts(2, 25);
    }

    @Test
    void clampsOutOfRangePageAndSizeAndSortsAscendingByCode() {
        AccountRepository accountRepository = mock(AccountRepository.class);
        LedgerService service = new LedgerService(
                accountRepository,
                mock(JournalEntryRepository.class),
                mock(JournalPostingRepository.class),
                mock(OutboxPublisher.class),
                mock(AuditRecorder.class),
                new AuditHelper()
        );

        AccountEntity entity = new AccountEntity("ACC-010", "Settlement Asset", AccountType.ASSET, "INR", false, Instant.now());
        when(accountRepository.findAll(any(Pageable.class)))
                .thenReturn(new PageImpl<>(List.of(entity)));

        Page<AccountView> minClamped = service.listAccounts(-5, 0);
        Page<AccountView> maxClamped = service.listAccounts(3, 999);

        assertThat(minClamped.getContent()).hasSize(1);
        assertThat(minClamped.getContent().get(0).code()).isEqualTo("ACC-010");
        assertThat(maxClamped.getContent()).hasSize(1);

        ArgumentCaptor<Pageable> captor = ArgumentCaptor.forClass(Pageable.class);
        verify(accountRepository, times(2)).findAll(captor.capture());

        List<Pageable> requests = captor.getAllValues();
        assertThat(requests.get(0).getPageNumber()).isEqualTo(0);
        assertThat(requests.get(0).getPageSize()).isEqualTo(1);
        assertThat(requests.get(0).getSort()).isEqualTo(Sort.by(Sort.Direction.ASC, "code"));

        assertThat(requests.get(1).getPageNumber()).isEqualTo(3);
        assertThat(requests.get(1).getPageSize()).isEqualTo(100);
        assertThat(requests.get(1).getSort()).isEqualTo(Sort.by(Sort.Direction.ASC, "code"));
    }
}
