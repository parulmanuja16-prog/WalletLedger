package com.airtribe.payment.WalletLedger.service;

public record StatementEvidence(
        long ledgerEntryId,
        long transferId,
        long accountId,
        long amountPaise) {
}
