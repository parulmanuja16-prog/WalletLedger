package com.airtribe.payment.WalletLedger.service;

public class InsufficientFundsException extends RuntimeException {
    public InsufficientFundsException() {
        super("Source wallet has insufficient funds");
    }
}
