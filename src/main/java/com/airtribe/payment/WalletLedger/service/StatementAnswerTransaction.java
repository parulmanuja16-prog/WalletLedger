package com.airtribe.payment.WalletLedger.service;

import com.airtribe.payment.WalletLedger.dto.StatementAnswerResponse;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.NoSuchElementException;

@Service
public class StatementAnswerTransaction {
    private final StatementDataAccess dataAccess;

    public StatementAnswerTransaction(StatementDataAccess dataAccess) {
        this.dataAccess = dataAccess;
    }

    @Transactional
    public StatementAnswerResponse execute(
            long userId,
            String question,
            ParsedStatementQuestion parsed) {
        if (!dataAccess.userExists(userId)) {
            throw new NoSuchElementException("User " + userId + " does not exist");
        }
        OffsetDateTime fromInclusive = parsed.from().atStartOfDay().atOffset(ZoneOffset.UTC);
        OffsetDateTime toExclusive = parsed.to().plusDays(1).atStartOfDay().atOffset(ZoneOffset.UTC);
        StatementQueryResult result = dataAccess.findResult(
                userId, parsed, fromInclusive, toExclusive);
        Long amountPaise = result.amountPaise();
        Long transferCount = result.transferCount();
        List<StatementEvidence> answerEvidence = result.evidence();
        String answer;

        switch (parsed.type()) {
            case 1 -> {
                answer = "Total sent to " + parsed.counterparty() + " from " + parsed.from()
                        + " through " + parsed.to() + " is " + amountPaise + " paise.";
            }
            case 2 -> {
                answer = "Total received from " + parsed.from() + " through " + parsed.to()
                        + " is " + amountPaise + " paise.";
            }
            case 3 -> {
                if (amountPaise == null) {
                    answer = "No transfers were found from " + parsed.from() + " through " + parsed.to() + ".";
                } else {
                    answer = "The largest transfer from " + parsed.from() + " through "
                            + parsed.to() + " was " + amountPaise + " paise.";
                }
            }
            case 4 -> {
                answer = "There were " + transferCount + " transfers from " + parsed.from()
                        + " through " + parsed.to() + ".";
            }
            default -> throw new UnsupportedStatementQuestionException();
        }

        long queryId = dataAccess.saveAnswer(userId, question, parsed.type(), answer,
                amountPaise, transferCount, answerEvidence);
        List<Long> transferIds = answerEvidence.stream()
                .map(StatementEvidence::transferId)
                .distinct()
                .sorted()
                .toList();
        List<Long> entryIds = answerEvidence.stream()
                .map(StatementEvidence::ledgerEntryId)
                .distinct()
                .sorted()
                .toList();
        return new StatementAnswerResponse(queryId, parsed.type(), answer, amountPaise,
                transferCount, transferIds, entryIds);
    }
}
