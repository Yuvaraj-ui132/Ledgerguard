package com.ledgerguard;

import com.ledgerguard.ledger.AccountType;
import com.ledgerguard.ledger.AccountView;
import com.ledgerguard.ledger.EntryType;
import com.ledgerguard.ledger.LedgerFacade;
import com.ledgerguard.ledger.PostJournalCommand;
import com.ledgerguard.ledger.PostingCommand;
import com.ledgerguard.ledger.PostingDirection;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@ActiveProfiles("test")
@Testcontainers
class ConcurrentDeadlockStressIT {

    private static final long INITIAL_BALANCE_PAISE = 100_000_000L; // ₹1,000,000.00
    private static final long TRANSFER_AMOUNT_PAISE = 10_000L;      // ₹100.00
    private static final int THREAD_COUNT = 100;

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"))
            .withDatabaseName("ledgerguard")
            .withUsername("ledgerguard")
            .withPassword("ledgerguard");

    @DynamicPropertySource
    static void registerDataSourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "20");
    }

    @Autowired
    private LedgerFacade ledgerFacade;

    @Test
    void handles100ConcurrentBidirectionalTransfersWithoutDeadlocksOrBalanceDrift() throws InterruptedException {
        AccountView accountA = ledgerFacade.createAccount("STRESS-A", "Stress Account A", AccountType.ASSET, "INR");
        AccountView accountB = ledgerFacade.createAccount("STRESS-B", "Stress Account B", AccountType.ASSET, "INR");
        AccountView funding = ledgerFacade.createAccount("STRESS-SEED", "Seed Capital", AccountType.LIABILITY, "INR");

        ledgerFacade.postJournalEntry(new PostJournalCommand(
                "SEED-A",
                "Initial funding for Account A",
                EntryType.ADJUSTMENT,
                "stress-setup",
                List.of(
                        new PostingCommand(accountA.id(), PostingDirection.DEBIT, INITIAL_BALANCE_PAISE),
                        new PostingCommand(funding.id(), PostingDirection.CREDIT, INITIAL_BALANCE_PAISE)
                )
        ));
        ledgerFacade.postJournalEntry(new PostJournalCommand(
                "SEED-B",
                "Initial funding for Account B",
                EntryType.ADJUSTMENT,
                "stress-setup",
                List.of(
                        new PostingCommand(accountB.id(), PostingDirection.DEBIT, INITIAL_BALANCE_PAISE),
                        new PostingCommand(funding.id(), PostingDirection.CREDIT, INITIAL_BALANCE_PAISE)
                )
        ));

        ExecutorService executor = Executors.newFixedThreadPool(THREAD_COUNT);
        CountDownLatch readyLatch = new CountDownLatch(THREAD_COUNT);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(THREAD_COUNT);

        AtomicInteger successCount = new AtomicInteger(0);
        List<Throwable> failures = Collections.synchronizedList(new ArrayList<>());

        for (int i = 0; i < THREAD_COUNT; i++) {
            final int index = i;
            final boolean aToB = (i % 2 == 0);
            executor.submit(() -> {
                readyLatch.countDown();
                try {
                    startLatch.await();
                    UUID source = aToB ? accountA.id() : accountB.id();
                    UUID target = aToB ? accountB.id() : accountA.id();

                    ledgerFacade.postJournalEntry(new PostJournalCommand(
                            "STRESS-TX-" + index + "-" + UUID.randomUUID(),
                            aToB ? "A -> B transfer" : "B -> A transfer",
                            EntryType.ADJUSTMENT,
                            "stress-worker-" + index,
                            List.of(
                                    new PostingCommand(target, PostingDirection.DEBIT, TRANSFER_AMOUNT_PAISE),
                                    new PostingCommand(source, PostingDirection.CREDIT, TRANSFER_AMOUNT_PAISE)
                            )
                    ));
                    successCount.incrementAndGet();
                } catch (Throwable t) {
                    failures.add(t);
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        assertThat(readyLatch.await(15, TimeUnit.SECONDS)).isTrue();
        startLatch.countDown();
        assertThat(doneLatch.await(60, TimeUnit.SECONDS)).isTrue();
        executor.shutdownNow();

        assertThat(failures).isEmpty();
        assertThat(successCount.get()).isEqualTo(THREAD_COUNT);
        assertThat(ledgerFacade.getAccount(accountA.id()).balancePaise()).isEqualTo(INITIAL_BALANCE_PAISE);
        assertThat(ledgerFacade.getAccount(accountB.id()).balancePaise()).isEqualTo(INITIAL_BALANCE_PAISE);
    }
}
