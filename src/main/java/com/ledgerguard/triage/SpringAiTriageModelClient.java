package com.ledgerguard.triage;

import com.ledgerguard.ledger.AccountView;
import com.ledgerguard.ledger.JournalEntryView;
import com.ledgerguard.reconciliation.ReconciliationBreakView;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.stream.Collectors;

@Component
@ConditionalOnBean(ChatClient.Builder.class)
@ConditionalOnProperty(name = "ledgerguard.triage.ai-enabled", havingValue = "true")
class SpringAiTriageModelClient implements TriageModelClient {

    private static final String PROMPT_VERSION = "v1.0";

    private final ChatClient chatClient;
    private final TriageInvestigationTools tools;
    private final PiiRedactor piiRedactor;
    private final String modelId;

    SpringAiTriageModelClient(
            ChatClient.Builder chatClientBuilder,
            TriageInvestigationTools tools,
            PiiRedactor piiRedactor,
            @Value("${spring.ai.openai.chat.options.model:gpt-4o-mini}") String modelId) {
        this.chatClient = chatClientBuilder.build();
        this.tools = tools;
        this.piiRedactor = piiRedactor;
        this.modelId = modelId;
    }

    @Override
    public TriageProposalOutput proposeResolution(
            ReconciliationBreakView breakView,
            List<AccountView> accounts,
            JournalEntryView candidateEntry) {
        String accountSummary = accounts.stream()
                .map(a -> a.id() + " | " + piiRedactor.redact(a.code()) + " | "
                        + piiRedactor.redact(a.name()) + " | " + a.accountType())
                .collect(Collectors.joining("\n"));

        String userPrompt = """
                Investigate this reconciliation break and propose a double-entry adjustment (or manual escalation):
                - breakId: %s
                - sourceProvider: %s
                - breakReason: %s
                - externalReference: %s
                - settledAmountPaise: %d
                - reportedFeePaise: %d
                - variancePaise: %d
                - redactedNarration: %s
                - candidateJournalEntryId: %s
                - candidateAmountPaise: %s

                Available Accounts:
                %s
                """.formatted(
                breakView.id(),
                piiRedactor.redact(breakView.sourceProvider()),
                breakView.breakReason(),
                piiRedactor.redact(breakView.externalReference()),
                breakView.settledAmountPaise(),
                breakView.reportedFeePaise(),
                breakView.variancePaise(),
                piiRedactor.redact(breakView.rawNarration()),
                breakView.candidateJournalEntryId(),
                candidateEntry != null ? String.valueOf(candidateEntry.totalAmountPaise()) : "NONE",
                accountSummary
        );

        return chatClient.prompt()
                .system("""
                        You are a fintech ledger reconciliation copilot.
                        You NEVER mutate the ledger directly; you only propose an adjustment using exact UUIDs from the provided accounts.
                        You may call findSimilarResolvedBreaks to inspect historically approved precedents for similar breaks.
                        Never propose an adjustmentAmountPaise exceeding |variancePaise|.
                        If evidence is ambiguous or accounts are missing, choose ESCALATE_MANUAL_INVESTIGATION with low confidence.
                        """)
                .user(userPrompt)
                .tools(tools)
                .call()
                .entity(TriageProposalOutput.class);
    }

    @Override
    public String modelId() {
        return modelId;
    }

    @Override
    public String promptVersion() {
        return PROMPT_VERSION;
    }
}
