package com.airtribe.payment.WalletLedger.service;

public class TransferConflictException extends RuntimeException {
    public TransferConflictException(String message) {
        super(message);
    }
}
