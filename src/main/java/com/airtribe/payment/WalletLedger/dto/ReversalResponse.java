package com.airtribe.payment.WalletLedger.dto;

import java.time.OffsetDateTime;

public record ReversalResponse(
        long id,
        long originalTransferId,
        long amountPaise,
        String currency,
        String status,
        OffsetDateTime createdAt) {
}
