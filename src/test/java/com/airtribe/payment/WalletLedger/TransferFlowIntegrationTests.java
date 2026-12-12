package com.airtribe.payment.WalletLedger;

import com.airtribe.payment.WalletLedger.support.DatabaseFixtures;
import com.airtribe.payment.WalletLedger.support.DatabaseFixtures.TestUser;
import com.airtribe.payment.WalletLedger.support.DatabaseFixtures.TestWallet;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@SpringBootTest
@AutoConfigureMockMvc
class TransferFlowIntegrationTests {
    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void topUpTransferWithdrawalAndReversalPreserveLedgerBalances() throws Exception {
        TestUser sender = DatabaseFixtures.createUserWithWallets(jdbc, transactionManager, 1);
        TestUser recipient = DatabaseFixtures.createUserWithWallets(jdbc, transactionManager, 1);
        TestWallet source = sender.wallets().getFirst();
        TestWallet destination = recipient.wallets().getFirst();

        MvcResult topUp = postExpect("/transfers/topup", UUID.randomUUID().toString(),
                """
                {"initiatedByUserId":%d,"walletId":%d,"amountPaise":100000}
                """.formatted(sender.id(), source.id()), 201);
        assertTrue(topUp.getResponse().getContentAsString().contains("\"status\":\"completed\""));

        MvcResult transfer = postExpect("/transfers", UUID.randomUUID().toString(),
                """
                {"initiatedByUserId":%d,"fromWalletId":%d,"toWalletId":%d,"amountPaise":2500}
                """.formatted(sender.id(), source.id(), destination.id()), 201);
        long transferId = jdbc.queryForObject(
                "SELECT id FROM transfers WHERE initiated_by_user_id = ? AND amount_paise = 2500",
                Long.class, sender.id());
        assertTrue(transfer.getResponse().getContentAsString().contains("\"status\":\"completed\""));

        postExpect("/transfers/withdraw", UUID.randomUUID().toString(),
                """
                {"initiatedByUserId":%d,"walletId":%d,"amountPaise":500}
                """.formatted(sender.id(), source.id()), 201);

        postExpect("/transfers/" + transferId + "/reverse", UUID.randomUUID().toString(), "{}", 201);

        assertEquals(99_500L, balance(source.id()));
        assertEquals(0L, balance(destination.id()));
        assertEquals(8, jdbc.queryForObject("""
                SELECT COUNT(*)
                  FROM ledger_entries le
                  JOIN transfers t ON t.id = le.transfer_id
                 WHERE t.initiated_by_user_id IN (?, ?)
                """, Integer.class, sender.id(), recipient.id()));

        postExpect("/transfers/" + transferId + "/reverse", UUID.randomUUID().toString(), "{}", 409);
    }

    @Test
    void insufficientFundsAndInvalidOwnershipDoNotPostTransfers() throws Exception {
        TestUser owner = DatabaseFixtures.createUserWithWallets(jdbc, transactionManager, 2);
        TestUser otherUser = DatabaseFixtures.createUserWithWallets(jdbc, transactionManager, 1);
        TestWallet source = owner.wallets().getFirst();
        TestWallet destination = owner.wallets().get(1);

        postExpect("/transfers", UUID.randomUUID().toString(),
                """
                {"initiatedByUserId":%d,"fromWalletId":%d,"toWalletId":%d,"amountPaise":1}
                """.formatted(owner.id(), source.id(), destination.id()), 409);
        postExpect("/transfers", UUID.randomUUID().toString(),
                """
                {"initiatedByUserId":%d,"fromWalletId":%d,"toWalletId":%d,"amountPaise":1}
                """.formatted(otherUser.id(), source.id(), destination.id()), 400);

        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM transfers WHERE initiated_by_user_id IN (?, ?)",
                Integer.class, owner.id(), otherUser.id()));
        assertEquals(0L, balance(source.id()));
    }

    @Test
    void concurrentOutgoingTransfersCannotOverspendWalletBalance() throws Exception {
        TestUser user = DatabaseFixtures.createUserWithWallets(jdbc, transactionManager, 2);
        TestWallet source = user.wallets().getFirst();
        TestWallet destination = user.wallets().get(1);
        postExpect("/transfers/topup", UUID.randomUUID().toString(),
                """
                {"initiatedByUserId":%d,"walletId":%d,"amountPaise":1000}
                """.formatted(user.id(), source.id()), 201);

        int requestCount = 8;
        ExecutorService executor = Executors.newFixedThreadPool(requestCount);
        CountDownLatch ready = new CountDownLatch(requestCount);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<MvcResult>> requests = new ArrayList<>();

        try {
            for (int index = 0; index < requestCount; index++) {
                String key = UUID.randomUUID().toString();
                String body = """
                        {"initiatedByUserId":%d,"fromWalletId":%d,"toWalletId":%d,"amountPaise":250}
                        """.formatted(user.id(), source.id(), destination.id());
                requests.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to start concurrent transfers");
                    }
                    return mockMvc.perform(post("/transfers")
                                    .header("Idempotency-Key", key)
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(body))
                            .andReturn();
                }));
            }

            assertTrue(ready.await(10, TimeUnit.SECONDS), "all transfer requests should be ready");
            start.countDown();
            int successfulTransfers = 0;
            int insufficientFundsResponses = 0;
            for (Future<MvcResult> request : requests) {
                var response = request.get(30, TimeUnit.SECONDS).getResponse();
                if (response.getStatus() == 201) {
                    successfulTransfers++;
                } else {
                    assertEquals(409, response.getStatus(), response.getContentAsString());
                    assertTrue(response.getContentAsString().contains("INSUFFICIENT_FUNDS"));
                    insufficientFundsResponses++;
                }
            }

            assertEquals(4, successfulTransfers);
            assertEquals(4, insufficientFundsResponses);
            assertEquals(0L, balance(source.id()));
            assertEquals(1000L, balance(destination.id()));
            assertEquals(4, jdbc.queryForObject("""
                    SELECT COUNT(*)
                      FROM transfers t
                      JOIN transfer_types tt ON tt.id = t.transfer_type_id
                     WHERE t.initiated_by_user_id = ? AND tt.code = 'peer_transfer'
                    """, Integer.class, user.id()));
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    private long balance(long walletId) {
        return jdbc.queryForObject("""
                SELECT a.balance_paise
                  FROM accounts a
                 WHERE a.wallet_id = ?
                """, Long.class, walletId);
    }

    private MvcResult postExpect(String path, String key, String body, int expectedStatus) throws Exception {
        MvcResult result = mockMvc.perform(post(path)
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn();
        assertEquals(expectedStatus, result.getResponse().getStatus(), result.getResponse().getContentAsString());
        return result;
    }
}
