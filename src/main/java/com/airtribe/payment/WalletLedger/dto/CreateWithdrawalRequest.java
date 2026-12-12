package com.airtribe.payment.WalletLedger.dto;

import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

public record CreateWithdrawalRequest(
        @Positive long initiatedByUserId,
        @Positive long walletId,
        @Positive long amountPaise,
        @Size(max = 1000) String note) {
}
