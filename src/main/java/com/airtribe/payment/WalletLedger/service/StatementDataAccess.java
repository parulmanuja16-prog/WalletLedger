package com.airtribe.payment.WalletLedger.service;

import java.time.OffsetDateTime;
import java.util.List;

public interface StatementDataAccess {
    boolean userExists(long userId);

    StatementQueryResult findResult(
            long userId,
            ParsedStatementQuestion question,
            OffsetDateTime fromInclusive,
            OffsetDateTime toExclusive);

    long saveAnswer(
            long userId,
            String question,
            int questionType,
            String answer,
            Long amountPaise,
            Long transferCount,
            List<StatementEvidence> evidence);
}
