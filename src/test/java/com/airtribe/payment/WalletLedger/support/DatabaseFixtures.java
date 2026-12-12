package com.airtribe.payment.WalletLedger.support;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

public final class DatabaseFixtures {
    private DatabaseFixtures() {
    }

    public static TestUser createUserWithWallets(
            JdbcTemplate jdbc, PlatformTransactionManager transactionManager, int walletCount) {
        return new TransactionTemplate(transactionManager).execute(status -> {
            String suffix = UUID.randomUUID().toString();
            long userId = jdbc.queryForObject("""
                    INSERT INTO users (name, email, phone)
                    VALUES (?, ?, ?)
                    RETURNING id
                    """, Long.class, "Integration " + suffix,
                    suffix + "@integration.walletledger.test", "+1" + suffix.replace("-", "").substring(0, 10));

            List<TestWallet> wallets = new ArrayList<>();
            for (int index = 1; index <= walletCount; index++) {
                long walletId = jdbc.queryForObject("""
                        INSERT INTO wallets (user_id, wallet_name)
                        VALUES (?, ?)
                        RETURNING id
                        """, Long.class, userId, "Wallet " + index);
                long accountId = jdbc.queryForObject("""
                        INSERT INTO accounts (wallet_id, account_type_id)
                        SELECT ?, id
                          FROM account_types
                         WHERE code = 'USER_WALLET'
                        RETURNING id
                        """, Long.class, walletId);
                wallets.add(new TestWallet(walletId, accountId));
            }
            return new TestUser(userId, List.copyOf(wallets));
        });
    }

    public record TestUser(long id, List<TestWallet> wallets) {
    }

    public record TestWallet(long id, long accountId) {
    }
}
