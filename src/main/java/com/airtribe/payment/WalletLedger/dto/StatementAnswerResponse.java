package com.airtribe.payment.WalletLedger.dto;

import java.util.List;

public record StatementAnswerResponse(
        long queryId,
        int type,
        String answer,
        Long amountPaise,
        Long transferCount,
        List<Long> transferIds,
        List<Long> ledgerEntryIds) {
}
