package com.airtribe.payment.WalletLedger.controller;

import com.airtribe.payment.WalletLedger.dto.ReconciliationRunResponse;
import com.airtribe.payment.WalletLedger.service.ReconciliationService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/admin/reconciliation")
public class AdminReconciliationController {
    private final ReconciliationService reconciliationService;

    public AdminReconciliationController(ReconciliationService reconciliationService) {
        this.reconciliationService = reconciliationService;
    }

    @PostMapping("/run")
    public ResponseEntity<ReconciliationRunResponse> runReconciliation() {
        return ResponseEntity.ok(reconciliationService.runNow());
    }

    @GetMapping("/runs/{id}")
    public ResponseEntity<ReconciliationRunResponse> getRun(@PathVariable long id) {
        return ResponseEntity.ok(reconciliationService.getRun(id));
    }
}
