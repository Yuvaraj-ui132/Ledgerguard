package com.ledgerguard.ledger;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

class LedgerV13MigrationTest {

    @Test
    void v13MigrationEnforcesLedgerImmutabilityTriggersAndLowercaseReferenceUniqueness() throws Exception {
        String sql = Files.readString(Path.of(
                "src/main/resources/db/migration/V13__harden_ledger_immutability_and_reference_uniqueness.sql"));

        assertThat(sql)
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
    }
}
