package com.airtribe.payment.WalletLedger.controller;

import com.airtribe.payment.WalletLedger.dto.CreateUserRequest;
import com.airtribe.payment.WalletLedger.dto.CreateWalletRequest;
import com.airtribe.payment.WalletLedger.dto.StatementAnswerResponse;
import com.airtribe.payment.WalletLedger.dto.StatementQuestionRequest;
import com.airtribe.payment.WalletLedger.dto.UserResponse;
import com.airtribe.payment.WalletLedger.dto.WalletResponse;
import com.airtribe.payment.WalletLedger.service.UserService;
import com.airtribe.payment.WalletLedger.service.WalletService;
import com.airtribe.payment.WalletLedger.service.StatementAnswerService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;

@RestController
@RequestMapping("/users")
public class UserController {
    private final UserService userService;
    private final WalletService walletService;
    private final StatementAnswerService statementAnswerService;

    public UserController(
            UserService userService,
            WalletService walletService,
            StatementAnswerService statementAnswerService) {
        this.userService = userService;
        this.walletService = walletService;
        this.statementAnswerService = statementAnswerService;
    }

    @PostMapping
    public ResponseEntity<UserResponse> createUser(@Valid @RequestBody CreateUserRequest request) {
        UserResponse user = userService.createUser(request);
        return ResponseEntity.created(URI.create("/users/" + user.id())).body(user);
    }

    @PostMapping("/{userId}/wallets")
    public ResponseEntity<WalletResponse> createWallet(
            @PathVariable long userId,
            @Valid @RequestBody CreateWalletRequest request) {
        WalletResponse wallet = walletService.createWallet(userId, request);
        return ResponseEntity.created(URI.create("/users/" + userId + "/wallets/" + wallet.id()))
                .body(wallet);
    }

    @PostMapping("/{userId}/statement/ask")
    public ResponseEntity<StatementAnswerResponse> askStatement(
            @PathVariable long userId,
            @Valid @RequestBody StatementQuestionRequest request) {
        return ResponseEntity.ok(statementAnswerService.answer(userId, request.question()));
    }
}