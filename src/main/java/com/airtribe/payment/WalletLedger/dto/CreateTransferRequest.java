package com.airtribe.payment.WalletLedger.dto;

import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

public record CreateTransferRequest(
        @Positive long initiatedByUserId,
        @Positive long fromWalletId,
        @Positive long toWalletId,
        @Positive long amountPaise,
        @Size(max = 1000) String note) {
}
