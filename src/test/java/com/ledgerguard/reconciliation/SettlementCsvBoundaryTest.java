package com.ledgerguard.reconciliation;

import com.ledgerguard.shared.AuditHelper;
import com.ledgerguard.shared.CorrelationIdFilter;
import com.ledgerguard.shared.GlobalExceptionHandler;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SettlementCsvBoundaryTest {

    private static final String VALID_HEADER =
            "external_reference,settled_amount_paise,reported_fee_paise,currency,settled_at,raw_narration";

    private SettlementCsvParser parser;
    private ReconciliationFacade reconciliationFacade;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        MDC.clear();
        parser = new SettlementCsvParser();
        reconciliationFacade = mock(ReconciliationFacade.class);
        when(reconciliationFacade.processCsvBatch(anyString(), anyString(), any(byte[].class), anyString()))
                .thenAnswer(invocation -> {
                    String batchRef = invocation.getArgument(0);
                    String provider = invocation.getArgument(1);
                    byte[] bytes = invocation.getArgument(2);
                    String actor = invocation.getArgument(3);
                    List<SettlementBatchItemInput> parsed = parser.parse(bytes);
                    Instant now = Instant.now();
                    return new ReconciliationBatchSummary(
                            UUID.randomUUID(),
                            batchRef,
                            provider,
                            "stub-sha256",
                            BatchStatus.COMPLETED,
                            parsed.size(),
                            parsed.size(),
                            0,
                            0,
                            0,
                            actor,
                            now,
                            now,
                            List.of(),
                            List.of()
                    );
                });

        ReconciliationController controller = new ReconciliationController(reconciliationFacade, new AuditHelper());
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new GlobalExceptionHandler())
                .addFilters(new CorrelationIdFilter())
                .build();
    }

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void rejectsZeroByteAndHeaderOnlyCsvUploadsWith400ProblemDetail() throws Exception {
        MockMultipartFile emptyFile = new MockMultipartFile(
                "file",
                "empty.csv",
                "text/csv",
                new byte[0]
        );

        mockMvc.perform(multipart("/api/v1/reconciliation/batches/upload")
                        .file(emptyFile)
                        .param("batchReference", "BATCH-EMPTY-01")
                        .param("sourceProvider", "RAZORPAY")
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "csv-empty-400"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(header().string(CorrelationIdFilter.CORRELATION_ID_HEADER, "csv-empty-400"))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.title").value("Invalid Request Parameter"))
                .andExpect(jsonPath("$.detail").value("Uploaded CSV file must not be empty"))
                .andExpect(jsonPath("$.correlationId").value("csv-empty-400"))
                .andExpect(jsonPath("$.timestamp").isNotEmpty());

        MockMultipartFile headerOnlyFile = csvPart(VALID_HEADER + "\n   \n");
        mockMvc.perform(multipart("/api/v1/reconciliation/batches/upload")
                        .file(headerOnlyFile)
                        .param("batchReference", "BATCH-HDR-ONLY")
                        .param("sourceProvider", "RAZORPAY")
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "csv-hdr-only-400"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.detail").value("Settlement CSV must contain a header row and at least one data row"))
                .andExpect(jsonPath("$.correlationId").value("csv-hdr-only-400"))
                .andExpect(jsonPath("$.timestamp").isNotEmpty());
    }

    @Test
    void rejectsMissingOrMisspelledRequiredColumnWith400ProblemDetail() throws Exception {
        String missingAmountColCsv = String.join("\n",
                "external_reference,settled_amount_inr,reported_fee_paise,currency,settled_at,raw_narration",
                "RZP_101,10000,0,INR,2026-12-01T10:15:30Z,UPI/SETTLE/RZP_101"
        );

        mockMvc.perform(multipart("/api/v1/reconciliation/batches/upload")
                        .file(csvPart(missingAmountColCsv))
                        .param("batchReference", "BATCH-MISSING-COL")
                        .param("sourceProvider", "RAZORPAY")
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "csv-col-400"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.detail").value("Missing required CSV header column: settled_amount_paise"))
                .andExpect(jsonPath("$.correlationId").value("csv-col-400"))
                .andExpect(jsonPath("$.timestamp").isNotEmpty());
    }

    @Test
    void rejectsMalformedNegativeAndZeroAmountsWithClearRowAndColumnDetail() throws Exception {
        String nonNumericAmountCsv = String.join("\n",
                VALID_HEADER,
                "RZP_101,100.50,0,INR,2026-12-01T10:15:30Z,RAZORPAY RZP_101"
        );

        mockMvc.perform(multipart("/api/v1/reconciliation/batches/upload")
                        .file(csvPart(nonNumericAmountCsv))
                        .param("batchReference", "BATCH-BAD-NUM")
                        .param("sourceProvider", "RAZORPAY")
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "csv-nan-400"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.detail").value("CSV row 2 invalid integer for settled_amount_paise: 100.50"))
                .andExpect(jsonPath("$.correlationId").value("csv-nan-400"));

        String negativeAmountCsv = String.join("\n",
                VALID_HEADER,
                "RZP_101,10000,0,INR,2026-12-01T10:15:30Z,RAZORPAY RZP_101",
                "RZP_102,-2500,0,INR,2026-12-01T10:16:30Z,RAZORPAY RZP_102"
        );

        mockMvc.perform(multipart("/api/v1/reconciliation/batches/upload")
                        .file(csvPart(negativeAmountCsv))
                        .param("batchReference", "BATCH-NEG-AMT")
                        .param("sourceProvider", "RAZORPAY")
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "csv-neg-400"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.detail").value("CSV row 3 settled_amount_paise must be positive: -2500"))
                .andExpect(jsonPath("$.correlationId").value("csv-neg-400"));

        String zeroAmountCsv = String.join("\n",
                VALID_HEADER,
                "RZP_103,0,0,INR,2026-12-01T10:17:30Z,RAZORPAY RZP_103"
        );
        assertThatThrownBy(() -> parser.parse(zeroAmountCsv.getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("CSV row 2")
                .hasMessageContaining("settled_amount_paise");

        String negativeFeeCsv = String.join("\n",
                VALID_HEADER,
                "RZP_104,10000,-10,INR,2026-12-01T10:18:30Z,RAZORPAY RZP_104"
        );
        assertThatThrownBy(() -> parser.parse(negativeFeeCsv.getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("CSV row 2")
                .hasMessageContaining("reported_fee_paise");
    }

    @Test
    void rejectsDuplicateExternalTransactionIdWithinSingleCsvBatch() throws Exception {
        String duplicateRefCsv = String.join("\n",
                VALID_HEADER,
                "RZP_DUP_001,10000,0,INR,2026-12-01T10:15:30Z,RAZORPAY RZP_DUP_001",
                "rzp_dup_001,10000,0,INR,2026-12-01T10:16:30Z,RAZORPAY RZP_DUP_001"
        );

        mockMvc.perform(multipart("/api/v1/reconciliation/batches/upload")
                        .file(csvPart(duplicateRefCsv))
                        .param("batchReference", "BATCH-DUP-REF")
                        .param("sourceProvider", "RAZORPAY")
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "csv-dup-400"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.detail").value("CSV row 3 duplicate external_reference in batch: rzp_dup_001"))
                .andExpect(jsonPath("$.correlationId").value("csv-dup-400"))
                .andExpect(jsonPath("$.timestamp").isNotEmpty());
    }

    @Test
    void rejectsOversizedCsvBatchExceeding5000Rows() {
        StringBuilder oversized = new StringBuilder(VALID_HEADER).append('\n');
        int excessRows = SettlementCsvParser.MAX_BATCH_ROWS + 1;
        for (int i = 1; i <= excessRows; i++) {
            oversized.append("RZP_ROW_").append(i)
                    .append(",1000,0,INR,2026-12-01T10:15:30Z,ROW ")
                    .append(i)
                    .append('\n');
        }

        byte[] bytes = oversized.toString().getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> parser.parse(bytes))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exceeds maximum allowed rows (" + SettlementCsvParser.MAX_BATCH_ROWS + ")");
    }

    @Test
    void parsesValidMultiRowCsvWithCrlfLineEndingsBomAndTrailingWhitespace() throws Exception {
        String crlfCsv = "\uFEFF"
                + " external_reference , settled_amount_paise , reported_fee_paise , currency , settled_at , raw_narration \r\n"
                + "  RZP_901  , 10000 , 0 , inr , 2026-12-01T10:15:30Z , \"UPI/SETTLE/RZP_901, EXACT\"  \r\n"
                + "RZP_902,24410,590,,2026-12-01T10:20:30+05:30,MDR+GST SETTLEMENT   \r\n"
                + "   \r\n";

        List<SettlementBatchItemInput> parsed = parser.parse(crlfCsv.getBytes(StandardCharsets.UTF_8));
        assertThat(parsed).hasSize(2);
        assertThat(parsed.get(0).externalReference()).isEqualTo("RZP_901");
        assertThat(parsed.get(0).settledAmountPaise()).isEqualTo(10_000L);
        assertThat(parsed.get(0).currency()).isEqualTo("INR");
        assertThat(parsed.get(0).rawNarration()).isEqualTo("UPI/SETTLE/RZP_901, EXACT");
        assertThat(parsed.get(1).externalReference()).isEqualTo("RZP_902");
        assertThat(parsed.get(1).reportedFeePaise()).isEqualTo(590L);
        assertThat(parsed.get(1).currency()).isEqualTo("INR");

        mockMvc.perform(multipart("/api/v1/reconciliation/batches/upload")
                        .file(csvPart(crlfCsv))
                        .param("batchReference", "BATCH-CRLF-OK")
                        .param("sourceProvider", "RAZORPAY")
                        .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "csv-crlf-201"))
                .andExpect(status().isCreated())
                .andExpect(header().string(CorrelationIdFilter.CORRELATION_ID_HEADER, "csv-crlf-201"))
                .andExpect(jsonPath("$.totalRows").value(2))
                .andExpect(jsonPath("$.status").value("COMPLETED"));
    }

    @Test
    void rejectsSpreadsheetFormulaInjectionPrefixesAcrossStringCells() throws Exception {
        for (String payload : List.of(
                "=CMD|' /C calc'!A0",
                "+SUM(1+1)",
                "@SUM(A1:A2)",
                "\t=1+1",
                "\"=HYPERLINK(\"\"http://evil.example\"\")\""
        )) {
            String hostileCsv = String.join("\n",
                    VALID_HEADER,
                    payload + ",10000,0,INR,2026-12-01T10:15:30Z,RAZORPAY NORMAL"
            );

            mockMvc.perform(multipart("/api/v1/reconciliation/batches/upload")
                            .file(csvPart(hostileCsv))
                            .param("batchReference", "BATCH-FORMULA-EXT")
                            .param("sourceProvider", "RAZORPAY")
                            .header(CorrelationIdFilter.CORRELATION_ID_HEADER, "csv-formula-400"))
                    .andExpect(status().isBadRequest())
                    .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                    .andExpect(jsonPath("$.status").value(400))
                    .andExpect(jsonPath("$.detail").value("CSV row 2 disallowed spreadsheet formula prefix in external_reference"))
                    .andExpect(jsonPath("$.correlationId").value("csv-formula-400"));
        }

        String hostileNarrationCsv = String.join("\n",
                VALID_HEADER,
                "RZP_SAFE_1,10000,0,INR,2026-12-01T10:15:30Z,\"\r+CMD|calc\""
        );
        assertThatThrownBy(() -> parser.parse(hostileNarrationCsv.getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("CSV row 2 disallowed spreadsheet formula prefix in raw_narration");
    }

    @Test
    void rejectsCsvNarrationExceeding2000CharsAndAllowsExactly2000Chars() {
        String maxNarrationCsv = String.join("\n",
                VALID_HEADER,
                "RZP_NAR_OK,10000,0,INR,2026-12-01T10:15:30Z," + "N".repeat(2_000)
        );
        assertThat(parser.parse(maxNarrationCsv.getBytes(StandardCharsets.UTF_8))).hasSize(1);

        String overNarrationCsv = String.join("\n",
                VALID_HEADER,
                "RZP_NAR_BAD,10000,0,INR,2026-12-01T10:15:30Z," + "N".repeat(2_001)
        );
        assertThatThrownBy(() -> parser.parse(overNarrationCsv.getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("CSV row 2")
                .hasMessageContaining("2000");
    }

    private MockMultipartFile csvPart(String content) {
        return new MockMultipartFile(
                "file",
                "settlement.csv",
                "text/csv",
                content.getBytes(StandardCharsets.UTF_8)
        );
    }
}
