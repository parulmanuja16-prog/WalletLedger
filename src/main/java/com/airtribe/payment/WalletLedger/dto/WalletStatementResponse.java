package com.airtribe.payment.WalletLedger.dto;

import java.util.List;

public record WalletStatementResponse(
        List<WalletStatementEntry> entries,
        int page,
        int size,
        long totalElements,
        long totalPages) {
}
