package com.airtribe.payment.WalletLedger.dto;

import java.time.OffsetDateTime;

public record WalletStatementEntry(
        long id,
        long transferId,
        String direction,
        long amountPaise,
        String transferType,
        String transferStatus,
        OffsetDateTime createdAt) {
}
