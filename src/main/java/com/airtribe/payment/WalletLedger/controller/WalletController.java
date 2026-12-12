package com.airtribe.payment.WalletLedger.controller;

import com.airtribe.payment.WalletLedger.dto.WalletBalanceResponse;
import com.airtribe.payment.WalletLedger.dto.WalletStatementCursorResponse;
import com.airtribe.payment.WalletLedger.dto.WalletStatementResponse;
import com.airtribe.payment.WalletLedger.service.WalletService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/wallets")
public class WalletController {
    private final WalletService walletService;

    public WalletController(WalletService walletService) {
        this.walletService = walletService;
    }

    @GetMapping("/{walletId}/balance")
    public ResponseEntity<WalletBalanceResponse> getBalance(@PathVariable long walletId) {
        return ResponseEntity.ok(walletService.getBalance(walletId));
    }

    @GetMapping("/{walletId}/statement")
    public ResponseEntity<WalletStatementResponse> getStatement(
            @PathVariable long walletId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ResponseEntity.ok(walletService.getStatement(walletId, page, size));
    }

    @GetMapping("/{walletId}/statement/cursor")
    public ResponseEntity<WalletStatementCursorResponse> getStatementCursor(
            @PathVariable long walletId,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "20") int size) {
        return ResponseEntity.ok(walletService.getStatementCursor(walletId, cursor, size));
    }
}
