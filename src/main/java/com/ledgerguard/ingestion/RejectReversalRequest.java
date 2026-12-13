package com.ledgerguard.ingestion;

import jakarta.validation.constraints.Size;

record RejectReversalRequest(
        @Size(max = 500) String reason
) {
}
