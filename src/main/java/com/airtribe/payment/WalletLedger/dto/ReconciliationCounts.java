package com.airtribe.payment.WalletLedger.dto;

public record ReconciliationCounts(
        long total,
        long globalBalance,
        long transferBalance,
        long storedBalance,
        long overdraft,
        long orphaned) {
}
