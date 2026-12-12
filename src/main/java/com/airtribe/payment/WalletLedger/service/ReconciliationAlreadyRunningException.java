package com.airtribe.payment.WalletLedger.service;

public class ReconciliationAlreadyRunningException extends RuntimeException {
    public ReconciliationAlreadyRunningException() {
        super("A ledger reconciliation run is already in progress");
    }
}
