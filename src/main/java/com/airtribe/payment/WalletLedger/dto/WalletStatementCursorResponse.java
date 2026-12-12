package com.airtribe.payment.WalletLedger.dto;

import java.util.List;

public record WalletStatementCursorResponse(
        List<WalletStatementEntry> entries,
        int size,
        String nextCursor) {
}
