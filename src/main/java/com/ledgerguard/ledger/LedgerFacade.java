package com.ledgerguard.ledger;

import org.springframework.data.domain.Page;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * Public module API for managing ledger accounts and posting/querying balanced double-entry journals.
 */
public interface LedgerFacade {

    AccountView createAccount(String code, String name, AccountType type, String currency);

    AccountView createAccount(String code, String name, AccountType type, String currency, boolean allowOverdraft);

    AccountView getAccount(UUID accountId);

    List<AccountView> listAccounts();

    Page<AccountView> listAccounts(int page, int size);

    PostedJournalResult postJournalEntry(PostJournalCommand command);

    JournalEntryResponse reverseJournal(UUID originalJournalId, String reason, String idempotencyKey);

    default JournalEntryResponse reverseJournal(
            UUID originalJournalId,
            String reason,
            String idempotencyKey,
            String secondApprover) {
        return reverseJournal(originalJournalId, reason, idempotencyKey);
    }

    ReversalRequestView requestReversal(UUID originalJournalId, String reason);

    JournalEntryResponse approveReversal(UUID requestId, String idempotencyKey);

    ReversalRequestView rejectReversal(UUID requestId, String reason);

    Page<ReversalRequestView> listReversalRequests(String status, int page, int size);

    List<JournalEntryView> findEntriesForReconciliation(EntryType entryType, Instant fromInclusive, Instant toInclusive);

    Page<JournalEntryView> listRecentJournals(int page, int size);

    Optional<JournalEntryView> findEntryByReferenceId(String referenceId);
}
