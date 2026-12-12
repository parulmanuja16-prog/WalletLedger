package com.airtribe.payment.WalletLedger.dto;

import java.time.OffsetDateTime;
import java.util.List;

public record ReconciliationRunResponse(
        long runId,
        OffsetDateTime startedAt,
        OffsetDateTime endedAt,
        String status,
        ReconciliationCounts counts,
        List<ReconciliationProblem> problems) {
}
