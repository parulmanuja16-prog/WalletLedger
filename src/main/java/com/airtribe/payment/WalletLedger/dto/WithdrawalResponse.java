package com.airtribe.payment.WalletLedger.dto;

import java.time.OffsetDateTime;

public record WithdrawalResponse(
        long id,
        long walletId,
        long amountPaise,
        String currency,
        String status,
        OffsetDateTime createdAt) {
}
