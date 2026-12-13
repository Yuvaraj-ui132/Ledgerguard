package com.ledgerguard.ledger;

import com.ledgerguard.audit.TrialBalanceSnapshot;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LedgerV13MigrationTest {

    @Test
    void v13MigrationRestoresImmutableChecksumAndV14AppliesEquityAndSafeDeduplication() throws Exception {
        String v13Sql = Files.readString(Path.of(
                "src/main/resources/db/migration/V13__harden_ledger_immutability_and_reference_uniqueness.sql"));
        String v14Sql = Files.readString(Path.of(
                "src/main/resources/db/migration/V14__add_equity_account_type_and_payment_allowlist.sql"));

        int v13DedupeIdx = v13Sql.indexOf("PARTITION BY LOWER(reference_id)");
        int v13UniqueIdx = v13Sql.indexOf("CREATE UNIQUE INDEX uq_journal_entries_reference_id_lower");
        assertThat(v13DedupeIdx).isGreaterThan(0);
        assertThat(v13UniqueIdx).isGreaterThan(v13DedupeIdx);

        assertThat(v13Sql)
                .doesNotContain("accounts_account_type_check")
                .contains("ROW_NUMBER() OVER")
                .contains("LEFT(je.id::text, 8)")
                .contains("CREATE UNIQUE INDEX uq_journal_entries_reference_id_lower")
                .contains("ON journal_entries (LOWER(reference_id))")
                .contains("BEFORE UPDATE OR DELETE ON journal_postings")
                .contains("BEFORE TRUNCATE ON journal_postings")
                .contains("BEFORE UPDATE OR DELETE ON journal_entries")
                .contains("BEFORE TRUNCATE ON journal_entries")
                .contains("OLD.status = 'POSTED'")
                .contains("NEW.status = 'REVERSED'")
                .contains("NEW.reference_id IS NOT DISTINCT FROM OLD.reference_id")
                .contains("NEW.currency IS NOT DISTINCT FROM OLD.currency");

        int dedupeIdx = v14Sql.indexOf("PARTITION BY LOWER(reference_id)");
        int uniqueIdx = v14Sql.indexOf("CREATE UNIQUE INDEX IF NOT EXISTS uq_journal_entries_reference_id_lower");

        assertThat(dedupeIdx).isGreaterThan(0);
        assertThat(uniqueIdx).isGreaterThan(dedupeIdx);

        assertThat(v14Sql)
                .contains("CHECK (account_type IN ('ASSET', 'LIABILITY', 'EQUITY', 'REVENUE', 'EXPENSE', 'CLEARING'))")
                .contains("ROW_NUMBER() OVER")
                .contains("LEFT(je.id::text, 8)")
                .contains("CREATE UNIQUE INDEX IF NOT EXISTS uq_journal_entries_reference_id_lower")
                .contains("ON journal_entries (LOWER(reference_id))");
    }

    @Test
    void trialBalanceProviderTracksEquityAccountBalances() {
        AccountRepository repo = mock(AccountRepository.class);
        AccountEntity asset = new AccountEntity("AST-1", "Cash", AccountType.ASSET, "INR", false, Instant.now());
        asset.setBalancePaise(100_000L);
        AccountEntity equity = new AccountEntity("EQ-1", "Owner Capital", AccountType.EQUITY, "INR", false, Instant.now());
        equity.setBalancePaise(100_000L);
        when(repo.findAll()).thenReturn(List.of(asset, equity));

        LedgerTrialBalanceProvider provider = new LedgerTrialBalanceProvider(repo);
        TrialBalanceSnapshot snapshot = provider.snapshot();

        assertThat(snapshot.totalAssetBalancePaise()).isEqualTo(100_000L);
        assertThat(snapshot.totalEquityBalancePaise()).isEqualTo(100_000L);
        assertThat(AccountType.EQUITY.isDebitNormal()).isFalse();
    }
}
