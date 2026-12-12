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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

@SpringBootTest
@AutoConfigureMockMvc
class IdempotencyIntegrationTests {
    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbc;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Test
    void identicalRequestReplaysAndDifferentBodyIsRejected() throws Exception {
        TestUser user = DatabaseFixtures.createUserWithWallets(jdbc, transactionManager, 1);
        TestWallet wallet = user.wallets().getFirst();
        String key = UUID.randomUUID().toString();
        String body = topUpBody(user.id(), wallet.id(), 3000);

        MvcResult first = topUp(key, body);
        MvcResult replay = topUp(key, body);
        MvcResult mismatch = topUp(key, topUpBody(user.id(), wallet.id(), 4000));

        assertEquals(201, first.getResponse().getStatus());
        assertEquals(first.getResponse().getContentAsString(), replay.getResponse().getContentAsString());
        assertEquals(422, mismatch.getResponse().getStatus());
        assertEquals(3000L, balance(wallet.id()));
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*)
                  FROM transfers t
                  JOIN transfer_types tt ON tt.id = t.transfer_type_id
                 WHERE t.initiated_by_user_id = ? AND tt.code = 'top_up'
                """, Integer.class, user.id()));
    }

    @Test
    void concurrentDuplicateRequestsCreateAtMostOneTransfer() throws Exception {
        TestUser user = DatabaseFixtures.createUserWithWallets(jdbc, transactionManager, 1);
        TestWallet wallet = user.wallets().getFirst();
        String key = UUID.randomUUID().toString();
        String body = topUpBody(user.id(), wallet.id(), 5000);
        int requestCount = 8;
        ExecutorService executor = Executors.newFixedThreadPool(requestCount);
        CountDownLatch ready = new CountDownLatch(requestCount);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<MvcResult>> requests = new ArrayList<>();

        try {
            for (int index = 0; index < requestCount; index++) {
                requests.add(executor.submit(() -> {
                    ready.countDown();
                    if (!start.await(10, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to start duplicate requests");
                    }
                    return topUp(key, body);
                }));
            }

            assertTrue(ready.await(10, TimeUnit.SECONDS), "all duplicate requests should be ready");
            start.countDown();
            int successfulResponses = 0;
            for (Future<MvcResult> request : requests) {
                var response = request.get(30, TimeUnit.SECONDS).getResponse();
                int status = response.getStatus();
                assertTrue(status == 201 || status == 409, "unexpected response status: " + status);
                if (status == 201) {
                    successfulResponses++;
                } else {
                    assertTrue(response.getContentAsString().contains("IDEMPOTENCY_IN_PROGRESS"));
                }
            }

            assertTrue(successfulResponses >= 1);
            assertEquals(5000L, balance(wallet.id()));
            assertEquals(1, jdbc.queryForObject("""
                    SELECT COUNT(*)
                      FROM transfers t
                      JOIN transfer_types tt ON tt.id = t.transfer_type_id
                     WHERE t.initiated_by_user_id = ? AND tt.code = 'top_up'
                    """, Integer.class, user.id()));
            assertEquals("completed", jdbc.queryForObject("""
                    SELECT status
                      FROM idempotency_keys
                     WHERE user_id = ? AND idempotency_key = CAST(? AS UUID)
                    """, String.class, user.id(), key));
        } finally {
            start.countDown();
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @Test
    void everyPostRequiresOneCanonicalUuidIdempotencyKey() throws Exception {
        TestUser user = DatabaseFixtures.createUserWithWallets(jdbc, transactionManager, 1);
        String body = topUpBody(user.id(), user.wallets().getFirst().id(), 100);

        MvcResult missing = mockMvc.perform(post("/transfers/topup")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn();
        MvcResult malformed = mockMvc.perform(post("/transfers/topup")
                        .header("Idempotency-Key", "not-a-uuid")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn();

        assertEquals(400, missing.getResponse().getStatus());
        assertEquals(400, malformed.getResponse().getStatus());
        assertFalse(missing.getResponse().getContentAsString().isBlank());
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM transfers WHERE initiated_by_user_id = ?",
                Integer.class, user.id()));
    }

    private MvcResult topUp(String key, String body) throws Exception {
        return mockMvc.perform(post("/transfers/topup")
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andReturn();
    }

    private static String topUpBody(long userId, long walletId, long amount) {
        return """
                {"initiatedByUserId":%d,"walletId":%d,"amountPaise":%d}
                """.formatted(userId, walletId, amount);
    }

    private long balance(long walletId) {
        return jdbc.queryForObject(
                "SELECT balance_paise FROM accounts WHERE wallet_id = ?", Long.class, walletId);
    }
}
