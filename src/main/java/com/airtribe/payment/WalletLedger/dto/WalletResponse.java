package com.airtribe.payment.WalletLedger.dto;

import java.time.OffsetDateTime;

public record WalletResponse(
        long id,
        long userId,
        String walletName,
        String currencyCode,
        long accountId,
        OffsetDateTime createdAt) {
}