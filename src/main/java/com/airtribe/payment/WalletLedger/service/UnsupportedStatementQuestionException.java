package com.airtribe.payment.WalletLedger.service;

public class UnsupportedStatementQuestionException extends RuntimeException {
    public UnsupportedStatementQuestionException() {
        super("I can only answer these four kinds of statement questions.");
    }
}
