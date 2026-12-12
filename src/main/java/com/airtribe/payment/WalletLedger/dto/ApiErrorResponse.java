package com.airtribe.payment.WalletLedger.dto;

public record ApiErrorResponse(String code, String message, String request_id) {
}
