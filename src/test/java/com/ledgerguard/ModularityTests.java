package com.ledgerguard;

import org.junit.jupiter.api.Test;
import org.springframework.modulith.core.ApplicationModule;
import org.springframework.modulith.core.ApplicationModules;

import static org.assertj.core.api.Assertions.assertThat;

class ModularityTests {

    @Test
    void verifiesModularStructure() {
        ApplicationModules modules = ApplicationModules.of(LedgerGuardApplication.class);
        modules.verify();

        assertThat(modules.stream().map(m -> m.getIdentifier().toString()))
                .containsExactlyInAnyOrder(
                        "ingestion",
                        "ledger",
                        "reconciliation",
                        "triage",
                        "approval",
                        "audit",
                        "outbox",
                        "shared"
                );
    }
}
