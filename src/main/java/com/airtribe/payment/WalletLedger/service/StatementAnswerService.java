package com.airtribe.payment.WalletLedger.service;

import com.airtribe.payment.WalletLedger.dto.StatementAnswerResponse;
import org.springframework.stereotype.Service;

@Service
public class StatementAnswerService {
    private final StatementQuestionParser parser;
    private final StatementAnswerTransaction answerTransaction;

    public StatementAnswerService(
            StatementQuestionParser parser,
            StatementAnswerTransaction answerTransaction) {
        this.parser = parser;
        this.answerTransaction = answerTransaction;
    }

    public StatementAnswerResponse answer(long userId, String question) {
        ParsedStatementQuestion parsed = parser.parse(question);
        return answerTransaction.execute(userId, question, parsed);
    }
}
