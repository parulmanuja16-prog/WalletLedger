package com.airtribe.payment.WalletLedger.dto;

public record ReconciliationProblem(
        String check,
        String id,
        String expected,
        String actual) {
}
