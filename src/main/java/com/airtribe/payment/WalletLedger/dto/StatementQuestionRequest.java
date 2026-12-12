package com.airtribe.payment.WalletLedger.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public record StatementQuestionRequest(
        @NotBlank @Size(max = 2000) String question) {
}
