package com.airtribe.payment.WalletLedger.service;

import java.util.List;

public record StatementQueryResult(
        Long amountPaise,
        Long transferCount,
        List<StatementEvidence> evidence) {
}
