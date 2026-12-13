package com.ledgerguard.reconciliation;

import com.ledgerguard.shared.AuditHelper;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;
import java.util.UUID;

@Validated
@RestController
@RequestMapping("/api/v1/reconciliation")
@RequiredArgsConstructor
class ReconciliationController {

    private final ReconciliationFacade reconciliationFacade;
    private final AuditHelper auditHelper;

    @PostMapping(value = "/batches/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    ReconciliationBatchSummary uploadCsvBatch(
            @RequestPart("file") MultipartFile file,
            @RequestParam("batchReference") @NotBlank @Size(max = 128) String batchReference,
            @RequestParam("sourceProvider") @NotBlank @Size(max = 64) String sourceProvider) throws IOException {
        if (file.isEmpty()) {
            throw new IllegalArgumentException("Uploaded CSV file must not be empty");
        }
        return reconciliationFacade.processCsvBatch(
                batchReference,
                sourceProvider,
                file.getBytes(),
                auditHelper.currentActor()
        );
    }

    @PostMapping(value = "/batches", consumes = MediaType.APPLICATION_JSON_VALUE)
    @ResponseStatus(HttpStatus.CREATED)
    ReconciliationBatchSummary ingestJsonBatch(@Valid @RequestBody CreateSettlementBatchRequest request) {
        List<SettlementBatchItemInput> items = request.items().stream()
                .map(CreateSettlementBatchRequest.ItemPayload::toInput)
                .toList();
        return reconciliationFacade.processJsonBatch(
                request.batchReference(),
                request.sourceProvider(),
                null,
                items,
                auditHelper.currentActor()
        );
    }

    @GetMapping("/batches")
    ResponseEntity<Page<SettlementBatchResponse>> listBatches(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "25") int size) {
        return ResponseEntity.ok(reconciliationFacade.listBatches(page, size));
    }

    @GetMapping("/batches/{batchId}")
    ReconciliationBatchSummary getBatch(@PathVariable UUID batchId) {
        return reconciliationFacade.getBatch(batchId);
    }

    @GetMapping("/breaks")
    ResponseEntity<Page<ReconciliationBreakView>> listBreaks(
            @RequestParam(value = "batchId", required = false) UUID batchId,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        return ResponseEntity.ok(reconciliationFacade.listBreaks(batchId, status, page, size));
    }

    @PostMapping("/breaks/{breakId}/dismiss-duplicate")
    ResponseEntity<ReconciliationBreakView> dismissDuplicateBreak(@PathVariable UUID breakId) {
        return ResponseEntity.ok(reconciliationFacade.dismissDuplicateBreak(breakId));
    }
}
