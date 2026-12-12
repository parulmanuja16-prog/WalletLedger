package com.airtribe.payment.WalletLedger.dto;

import java.time.OffsetDateTime;

public record UserResponse(
        long id,
        String name,
        String email,
        String phone,
        String kycStatus,
        OffsetDateTime createdAt) {
}