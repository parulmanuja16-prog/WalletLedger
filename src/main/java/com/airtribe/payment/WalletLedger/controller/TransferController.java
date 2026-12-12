package com.airtribe.payment.WalletLedger.controller;

import com.airtribe.payment.WalletLedger.dto.CreateTransferRequest;
import com.airtribe.payment.WalletLedger.dto.CreateTopUpRequest;
import com.airtribe.payment.WalletLedger.dto.CreateWithdrawalRequest;
import com.airtribe.payment.WalletLedger.dto.TopUpResponse;
import com.airtribe.payment.WalletLedger.dto.TransferResponse;
import com.airtribe.payment.WalletLedger.dto.WithdrawalResponse;
import com.airtribe.payment.WalletLedger.dto.ReversalResponse;
import com.airtribe.payment.WalletLedger.service.TransferService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;

@RestController
@RequestMapping("/transfers")
public class TransferController {
    private final TransferService transferService;

    public TransferController(TransferService transferService) {
        this.transferService = transferService;
    }

    @PostMapping
    public ResponseEntity<TransferResponse> createTransfer(
            @Valid @RequestBody CreateTransferRequest request) {
        TransferResponse transfer = transferService.createTransfer(request);
            if ("held".equals(transfer.status())) {
                return ResponseEntity.accepted().body(transfer);
            }
            return ResponseEntity.status(HttpStatus.CREATED)
                .location(URI.create("/transfers/" + transfer.id()))
                .body(transfer);
    }

    @PostMapping("/topup")
    public ResponseEntity<TopUpResponse> createTopUp(
            @Valid @RequestBody CreateTopUpRequest request) {
        TopUpResponse topUp = transferService.createTopUp(request);
        return ResponseEntity.created(URI.create("/transfers/" + topUp.id())).body(topUp);
    }

    @PostMapping("/withdraw")
    public ResponseEntity<WithdrawalResponse> createWithdrawal(
            @Valid @RequestBody CreateWithdrawalRequest request) {
        WithdrawalResponse withdrawal = transferService.createWithdrawal(request);
            if ("held".equals(withdrawal.status())) {
                return ResponseEntity.accepted().body(withdrawal);
            }
            return ResponseEntity.created(URI.create("/transfers/" + withdrawal.id())).body(withdrawal);
    }

    @PostMapping("/{transferId}/reverse")
    public ResponseEntity<ReversalResponse> reverseTransfer(@PathVariable long transferId) {
        ReversalResponse reversal = transferService.reverseTransfer(transferId);
        return ResponseEntity.created(URI.create("/transfers/" + reversal.id())).body(reversal);
    }
}
