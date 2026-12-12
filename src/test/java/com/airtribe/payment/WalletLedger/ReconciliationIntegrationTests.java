package com.airtribe.payment.WalletLedger;

import com.airtribe.payment.WalletLedger.dto.ReconciliationRunResponse;
import com.airtribe.payment.WalletLedger.support.DatabaseFixtures;
import com.airtribe.payment.WalletLedger.support.DatabaseFixtures.TestUser;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.airtribe.payment.WalletLedger.service.ReconciliationService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
class ReconciliationIntegrationTests {
    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private ReconciliationService reconciliationService;

    @Test
    void reportsPendingTransferWithoutLedgerEntriesAndCanLoadRunAgain() {
        TestUser user = DatabaseFixtures.createUserWithWallets(jdbc, transactionManager, 2);
        ReconciliationRunResponse baseline = reconciliationService.runNow();
        long sourceAccountId = user.wallets().getFirst().accountId();
        long destinationAccountId = user.wallets().get(1).accountId();
        long transferId = new TransactionTemplate(transactionManager).execute(status ->
                jdbc.queryForObject("""
                        INSERT INTO transfers (
                            transfer_type_id, transfer_status_id, from_account_id, to_account_id,
                            amount_paise, currency, initiated_by_user_id
                        )
                        SELECT tt.id, ts.id, ?, ?, 250, 'INR', ?
                          FROM transfer_types tt
                          CROSS JOIN transfer_statuses ts
                         WHERE tt.code = 'peer_transfer' AND ts.code = 'pending'
                        RETURNING id
                        """, Long.class, sourceAccountId, destinationAccountId, user.id()));

        ReconciliationRunResponse run = reconciliationService.runNow();
        ReconciliationRunResponse loaded = reconciliationService.getRun(run.runId());

        assertEquals("completed", run.status());
        assertEquals(baseline.counts().orphaned() + 1, run.counts().orphaned());
        assertTrue(run.problems().stream().anyMatch(problem ->
                "orphan_transfer".equals(problem.check())
                        && Long.toString(transferId).equals(problem.id())));
        assertEquals(run.problems(), loaded.problems());
        assertEquals(run.counts(), loaded.counts());
    }
}
