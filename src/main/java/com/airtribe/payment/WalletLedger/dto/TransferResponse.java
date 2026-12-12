package com.airtribe.payment.WalletLedger.dto;

import java.time.OffsetDateTime;

public record TransferResponse(
        long id,
        long fromWalletId,
        long toWalletId,
        long amountPaise,
        String currency,
        String status,
        OffsetDateTime createdAt) {
}
