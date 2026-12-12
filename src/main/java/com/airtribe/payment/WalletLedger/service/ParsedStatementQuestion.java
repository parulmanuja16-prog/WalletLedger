package com.airtribe.payment.WalletLedger.service;

import java.time.LocalDate;

public record ParsedStatementQuestion(int type, String counterparty, LocalDate from, LocalDate to) {
}
