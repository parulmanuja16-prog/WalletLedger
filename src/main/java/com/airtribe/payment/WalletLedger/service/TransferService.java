package com.airtribe.payment.WalletLedger.service;

import com.airtribe.payment.WalletLedger.dto.CreateTransferRequest;
import com.airtribe.payment.WalletLedger.dto.CreateTopUpRequest;
import com.airtribe.payment.WalletLedger.dto.CreateWithdrawalRequest;
import com.airtribe.payment.WalletLedger.dto.TopUpResponse;
import com.airtribe.payment.WalletLedger.dto.TransferResponse;
import com.airtribe.payment.WalletLedger.dto.WithdrawalResponse;
import com.airtribe.payment.WalletLedger.dto.ReversalResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Objects;

@Service
public class TransferService {
    private final JdbcTemplate jdbc;

    public TransferService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TransferResponse createTransfer(CreateTransferRequest request) {
        if (request.fromWalletId() == request.toWalletId()) {
            throw new IllegalArgumentException("Source and destination wallets must differ");
        }

        List<WalletAccount> walletCandidates = jdbc.query("""
                SELECT w.id AS wallet_id, w.user_id, a.id AS account_id, a.balance_paise,
                       a.account_status
                  FROM wallets w
                  JOIN accounts a ON a.wallet_id = w.id
                  JOIN account_types at ON at.id = a.account_type_id
                 WHERE w.id IN (?, ?) AND at.code = 'USER_WALLET'
                 ORDER BY a.id
                """, (resultSet, rowNumber) -> new WalletAccount(
                resultSet.getLong("wallet_id"),
                resultSet.getLong("user_id"),
                resultSet.getLong("account_id"),
                resultSet.getLong("balance_paise"),
                resultSet.getString("account_status")),
                request.fromWalletId(), request.toWalletId());

        if (walletCandidates.size() != 2) {
            throw new NoSuchElementException("Source or destination wallet does not exist");
        }

        List<AccountSnapshot> lockedAccounts = lockAccounts(
                walletCandidates.get(0).accountId(), walletCandidates.get(1).accountId());
        Map<Long, WalletAccount> accountsByWalletId = new HashMap<>();
        for (WalletAccount account : walletCandidates) {
            AccountSnapshot snapshot = findLockedAccount(lockedAccounts, account.accountId());
            accountsByWalletId.put(account.walletId(), new WalletAccount(
                    account.walletId(), account.userId(), account.accountId(),
                    snapshot.balancePaise(), snapshot.status()));
        }
        WalletAccount source = Objects.requireNonNull(accountsByWalletId.get(request.fromWalletId()));
        WalletAccount destination = Objects.requireNonNull(accountsByWalletId.get(request.toWalletId()));

        if (source.userId() != request.initiatedByUserId()) {
            throw new IllegalArgumentException("Initiating user does not own the source wallet");
        }
        if (!"active".equals(source.status()) || !"active".equals(destination.status())) {
            throw new IllegalArgumentException("Both wallets must be active");
        }
        if (source.balancePaise() < request.amountPaise()) {
            throw new InsufficientFundsException();
        }

        CreatedTransfer created = jdbc.queryForObject("""
                INSERT INTO transfers (
                    transfer_type_id, transfer_status_id, from_account_id, to_account_id,
                    amount_paise, currency, initiated_by_user_id, note
                )
                SELECT tt.id, ts.id, ?, ?, ?, 'INR', ?, ?
                  FROM transfer_types tt
                  CROSS JOIN transfer_statuses ts
                 WHERE tt.code = 'peer_transfer' AND ts.code = 'pending'
                RETURNING id, created_at
                """, (resultSet, rowNumber) -> new CreatedTransfer(
                resultSet.getLong("id"),
                resultSet.getObject("created_at", OffsetDateTime.class)),
                source.accountId(), destination.accountId(), request.amountPaise(),
                request.initiatedByUserId(), request.note());

        List<RiskRule> firedRules = evaluateOutgoingRules(source.accountId(),
                source.walletId(), destination.walletId(), request.amountPaise());
        boolean held = firedRules.stream().anyMatch(rule -> "hold".equals(rule.action()));
        saveRiskFlags(created.id(), source.walletId(), firedRules);
        setTransferActor(request.initiatedByUserId(), "POST /transfers");

        if (held) {
            updateTransferStatus(created.id(), "held");
            return new TransferResponse(created.id(), request.fromWalletId(), request.toWalletId(),
                    request.amountPaise(), "INR", "held", created.createdAt());
        }

        jdbc.update("""
                INSERT INTO ledger_entries (transfer_id, account_id, direction, amount_paise)
                VALUES (?, ?, 'debit', ?), (?, ?, 'credit', ?)
                """, created.id(), source.accountId(), request.amountPaise(),
                created.id(), destination.accountId(), request.amountPaise());

        updateTransferStatus(created.id(), "completed");

        return new TransferResponse(created.id(), request.fromWalletId(), request.toWalletId(),
                request.amountPaise(), "INR", "completed", created.createdAt());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TopUpResponse createTopUp(CreateTopUpRequest request) {
        WalletAccount walletCandidate = findWalletAccount(request.walletId());
        long cashInAccountId = findSystemAccountId("CASH_IN");
        List<AccountSnapshot> lockedAccounts = lockAccounts(walletCandidate.accountId(), cashInAccountId);
        WalletAccount wallet = asWalletAccount(
                findLockedAccount(lockedAccounts, walletCandidate.accountId()));
        if (wallet.userId() != request.initiatedByUserId()) {
            throw new IllegalArgumentException("Initiating user does not own the wallet");
        }
        if (!"active".equals(wallet.status())) {
            throw new IllegalArgumentException("Wallet must be active");
        }

        CreatedTransfer created = jdbc.queryForObject("""
                INSERT INTO transfers (
                    transfer_type_id, transfer_status_id, from_account_id, to_account_id,
                    amount_paise, currency, initiated_by_user_id, note
                )
                SELECT tt.id, ts.id, ?, ?, ?, 'INR', ?, ?
                  FROM transfer_types tt
                  CROSS JOIN transfer_statuses ts
                 WHERE tt.code = 'top_up' AND ts.code = 'pending'
                RETURNING id, created_at
                """, (resultSet, rowNumber) -> new CreatedTransfer(
                resultSet.getLong("id"),
                resultSet.getObject("created_at", OffsetDateTime.class)),
                cashInAccountId, wallet.accountId(), request.amountPaise(),
                request.initiatedByUserId(), request.note());

        jdbc.update("""
                INSERT INTO ledger_entries (transfer_id, account_id, direction, amount_paise)
                VALUES (?, ?, 'debit', ?), (?, ?, 'credit', ?)
                """, created.id(), cashInAccountId, request.amountPaise(),
                created.id(), wallet.accountId(), request.amountPaise());

        jdbc.queryForObject("""
                SELECT set_config('app.actor_type', 'user', TRUE),
                       set_config('app.actor_user_id', ?, TRUE),
                       set_config('app.actor_reference', 'POST /transfers/topup', TRUE)
                """, (resultSet, rowNumber) -> resultSet.getString(1),
                Long.toString(request.initiatedByUserId()));

        jdbc.update("""
                UPDATE transfers
                   SET transfer_status_id = (
                       SELECT id FROM transfer_statuses WHERE code = 'completed'
                   )
                 WHERE id = ?
                """, created.id());

        return new TopUpResponse(created.id(), request.walletId(), request.amountPaise(),
                "INR", "completed", created.createdAt());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public WithdrawalResponse createWithdrawal(CreateWithdrawalRequest request) {
        WalletAccount walletCandidate = findWalletAccount(request.walletId());
        long cashOutAccountId = findSystemAccountId("CASH_OUT");
        List<AccountSnapshot> lockedAccounts = lockAccounts(walletCandidate.accountId(), cashOutAccountId);
        WalletAccount wallet = asWalletAccount(
                findLockedAccount(lockedAccounts, walletCandidate.accountId()));
        if (wallet.userId() != request.initiatedByUserId()) {
            throw new IllegalArgumentException("Initiating user does not own the wallet");
        }
        if (!"active".equals(wallet.status())) {
            throw new IllegalArgumentException("Wallet must be active");
        }
        if (wallet.balancePaise() < request.amountPaise()) {
            throw new InsufficientFundsException();
        }

        CreatedTransfer created = jdbc.queryForObject("""
                INSERT INTO transfers (
                    transfer_type_id, transfer_status_id, from_account_id, to_account_id,
                    amount_paise, currency, initiated_by_user_id, note
                )
                SELECT tt.id, ts.id, ?, ?, ?, 'INR', ?, ?
                  FROM transfer_types tt
                  CROSS JOIN transfer_statuses ts
                 WHERE tt.code = 'withdrawal' AND ts.code = 'pending'
                RETURNING id, created_at
                """, (resultSet, rowNumber) -> new CreatedTransfer(
                resultSet.getLong("id"),
                resultSet.getObject("created_at", OffsetDateTime.class)),
                wallet.accountId(), cashOutAccountId, request.amountPaise(),
                request.initiatedByUserId(), request.note());

        List<RiskRule> firedRules = evaluateOutgoingRules(wallet.accountId(),
                wallet.walletId(), null, request.amountPaise());
        boolean held = firedRules.stream().anyMatch(rule -> "hold".equals(rule.action()));
        saveRiskFlags(created.id(), wallet.walletId(), firedRules);
        setTransferActor(request.initiatedByUserId(), "POST /transfers/withdraw");

        if (held) {
            updateTransferStatus(created.id(), "held");
            return new WithdrawalResponse(created.id(), request.walletId(), request.amountPaise(),
                    "INR", "held", created.createdAt());
        }

        jdbc.update("""
                INSERT INTO ledger_entries (transfer_id, account_id, direction, amount_paise)
                VALUES (?, ?, 'debit', ?), (?, ?, 'credit', ?)
                """, created.id(), wallet.accountId(), request.amountPaise(),
                created.id(), cashOutAccountId, request.amountPaise());

        updateTransferStatus(created.id(), "completed");

        return new WithdrawalResponse(created.id(), request.walletId(), request.amountPaise(),
                "INR", "completed", created.createdAt());
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ReversalResponse reverseTransfer(long transferId) {
        List<OriginalTransfer> originals = jdbc.query("""
                SELECT t.id, t.transfer_type_id, tt.code AS transfer_type,
                       ts.code AS transfer_status, t.from_account_id, t.to_account_id,
                       t.amount_paise, t.currency, t.initiated_by_user_id, t.created_at
                  FROM transfers t
                  JOIN transfer_types tt ON tt.id = t.transfer_type_id
                  JOIN transfer_statuses ts ON ts.id = t.transfer_status_id
                 WHERE t.id = ?
                 FOR UPDATE OF t
                """, (resultSet, rowNumber) -> new OriginalTransfer(
                resultSet.getLong("id"),
                resultSet.getString("transfer_type"),
                resultSet.getString("transfer_status"),
                resultSet.getLong("from_account_id"),
                resultSet.getLong("to_account_id"),
                resultSet.getLong("amount_paise"),
                resultSet.getString("currency").trim(),
                resultSet.getLong("initiated_by_user_id"),
                resultSet.getObject("created_at", OffsetDateTime.class)),
                transferId);

        if (originals.isEmpty()) {
            throw new NoSuchElementException("Transfer " + transferId + " does not exist");
        }

        OriginalTransfer original = originals.getFirst();
        if ("reversal".equals(original.type()) || !"completed".equals(original.status())) {
            throw new TransferConflictException("Only completed non-reversal transfers can be reversed");
        }

        Boolean alreadyReversed = jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM transfers WHERE reversal_of_transfer_id = ?)",
                Boolean.class, transferId);
        if (Boolean.TRUE.equals(alreadyReversed)) {
            throw new TransferConflictException("Transfer " + transferId + " has already been reversed");
        }

        jdbc.query("""
                SELECT id
                  FROM accounts
                 WHERE id IN (?, ?)
                 ORDER BY id
                 FOR UPDATE
                """, (resultSet, rowNumber) -> resultSet.getLong("id"),
                original.fromAccountId(), original.toAccountId());

        CreatedTransfer reversal = jdbc.queryForObject("""
                INSERT INTO transfers (
                    transfer_type_id, transfer_status_id, from_account_id, to_account_id,
                    amount_paise, currency, initiated_by_user_id, reversal_of_transfer_id
                )
                SELECT tt.id, ts.id, ?, ?, ?, ?, ?, ?
                  FROM transfer_types tt
                  CROSS JOIN transfer_statuses ts
                 WHERE tt.code = 'reversal' AND ts.code = 'pending'
                RETURNING id, created_at
                """, (resultSet, rowNumber) -> new CreatedTransfer(
                resultSet.getLong("id"),
                resultSet.getObject("created_at", OffsetDateTime.class)),
                original.toAccountId(), original.fromAccountId(), original.amountPaise(),
                original.currency(), original.initiatedByUserId(), transferId);

        int reversedEntries = jdbc.update("""
                INSERT INTO ledger_entries (transfer_id, account_id, direction, amount_paise)
                SELECT ?, account_id,
                       CASE direction WHEN 'debit' THEN 'credit' ELSE 'debit' END,
                       amount_paise
                  FROM ledger_entries
                 WHERE transfer_id = ?
                """, reversal.id(), transferId);
        if (reversedEntries == 0) {
            throw new TransferConflictException("Transfer " + transferId + " has no ledger entries to reverse");
        }

        jdbc.queryForObject("""
                SELECT set_config('app.actor_type', 'user', TRUE),
                       set_config('app.actor_user_id', ?, TRUE),
                       set_config('app.actor_reference', 'POST /transfers/' || ? || '/reverse', TRUE)
                """, (resultSet, rowNumber) -> resultSet.getString(1),
                Long.toString(original.initiatedByUserId()), Long.toString(transferId));

        jdbc.update("""
                UPDATE transfers
                   SET transfer_status_id = (
                       SELECT id FROM transfer_statuses WHERE code = 'reversed'
                   )
                 WHERE id = ?
                """, transferId);
        jdbc.update("""
                UPDATE transfers
                   SET transfer_status_id = (
                       SELECT id FROM transfer_statuses WHERE code = 'completed'
                   )
                 WHERE id = ?
                """, reversal.id());

        return new ReversalResponse(reversal.id(), transferId, original.amountPaise(),
                original.currency(), "completed", reversal.createdAt());
    }

    private List<RiskRule> evaluateOutgoingRules(
            long sourceAccountId,
            long sourceWalletId,
            Long recipientWalletId,
            long amountPaise) {
        List<RiskRule> rules = jdbc.query("""
                SELECT code, threshold_value, window_seconds, action
                  FROM risk_rules
                 WHERE enabled = TRUE
                 FOR SHARE
                """, (resultSet, rowNumber) -> new RiskRule(
                resultSet.getString("code"),
                resultSet.getBigDecimal("threshold_value"),
                resultSet.getLong("window_seconds"),
                resultSet.getString("action")));

        List<RiskRule> firedRules = new ArrayList<>();
        for (RiskRule rule : rules) {
            boolean fired = switch (rule.code()) {
                case "velocity" -> velocityRuleFired(sourceAccountId, rule);
                case "amount_spike" -> amountSpikeRuleFired(sourceAccountId, amountPaise, rule);
                case "new_payee_large" -> recipientWalletId != null
                        && newPayeeRuleFired(recipientWalletId, amountPaise, rule);
                default -> false;
            };
            if (fired) {
                firedRules.add(rule);
            }
        }
        return firedRules;
    }

    private boolean velocityRuleFired(long accountId, RiskRule rule) {
        Long outgoingCount = jdbc.queryForObject("""
                SELECT COUNT(*)
                  FROM transfers t
                  JOIN transfer_statuses ts ON ts.id = t.transfer_status_id
                  JOIN transfer_types tt ON tt.id = t.transfer_type_id
                 WHERE t.from_account_id = ?
                   AND t.created_at >= clock_timestamp() - (? * INTERVAL '1 second')
                   AND ts.code IN ('completed', 'held')
                   AND tt.code IN ('peer_transfer', 'withdrawal')
                """, Long.class, accountId, rule.windowSeconds());
        return BigDecimal.valueOf(Objects.requireNonNull(outgoingCount) + 1)
                .compareTo(rule.threshold()) > 0;
    }

    private boolean amountSpikeRuleFired(long accountId, long amountPaise, RiskRule rule) {
        BigDecimal averageAmount = jdbc.queryForObject("""
                SELECT AVG(t.amount_paise)
                  FROM transfers t
                  JOIN transfer_statuses ts ON ts.id = t.transfer_status_id
                  JOIN transfer_types tt ON tt.id = t.transfer_type_id
                 WHERE t.from_account_id = ?
                   AND t.created_at >= clock_timestamp() - (? * INTERVAL '1 second')
                   AND ts.code = 'completed'
                   AND tt.code IN ('peer_transfer', 'withdrawal')
                """, BigDecimal.class, accountId, rule.windowSeconds());
        return averageAmount != null
                && BigDecimal.valueOf(amountPaise)
                .compareTo(averageAmount.multiply(rule.threshold())) > 0;
    }

    private boolean newPayeeRuleFired(long recipientWalletId, long amountPaise, RiskRule rule) {
        Boolean previousTransfersExist = jdbc.queryForObject("""
                SELECT EXISTS (
                    SELECT 1
                      FROM transfers t
                      JOIN transfer_types tt ON tt.id = t.transfer_type_id
                      JOIN transfer_statuses ts ON ts.id = t.transfer_status_id
                      JOIN accounts recipient_account ON recipient_account.id = t.to_account_id
                     WHERE recipient_account.wallet_id = ?
                       AND tt.code = 'peer_transfer'
                       AND ts.code IN ('completed', 'held')
                )
                """, Boolean.class, recipientWalletId);
        return !Boolean.TRUE.equals(previousTransfersExist)
                && BigDecimal.valueOf(amountPaise).compareTo(rule.threshold()) > 0;
    }

    private void saveRiskFlags(long transferId, long walletId, List<RiskRule> rules) {
        for (RiskRule rule : rules) {
            jdbc.update("""
                    INSERT INTO risk_flags (transfer_id, wallet_id, rule_code)
                    VALUES (?, ?, ?)
                    """, transferId, walletId, rule.code());
        }
    }

    private void setTransferActor(long userId, String reference) {
        jdbc.queryForObject("""
                SELECT set_config('app.actor_type', 'user', TRUE),
                       set_config('app.actor_user_id', ?, TRUE),
                       set_config('app.actor_reference', ?, TRUE)
                """, (resultSet, rowNumber) -> resultSet.getString(1),
                Long.toString(userId), reference);
    }

    private void updateTransferStatus(long transferId, String status) {
        jdbc.update("""
                UPDATE transfers
                   SET transfer_status_id = (
                       SELECT id FROM transfer_statuses WHERE code = ?
                   )
                 WHERE id = ?
                """, status, transferId);
    }

    private WalletAccount findWalletAccount(long walletId) {
        List<WalletAccount> accounts = jdbc.query("""
                SELECT w.id AS wallet_id, w.user_id, a.id AS account_id, a.balance_paise,
                       a.account_status
                  FROM wallets w
                  JOIN accounts a ON a.wallet_id = w.id
                  JOIN account_types at ON at.id = a.account_type_id
                 WHERE w.id = ? AND at.code = 'USER_WALLET'
                """, (resultSet, rowNumber) -> new WalletAccount(
                resultSet.getLong("wallet_id"),
                resultSet.getLong("user_id"),
                resultSet.getLong("account_id"),
                resultSet.getLong("balance_paise"),
                resultSet.getString("account_status")),
                walletId);
        if (accounts.isEmpty()) {
            throw new NoSuchElementException("Wallet " + walletId + " does not exist");
        }
        return accounts.getFirst();
    }

    private long findSystemAccountId(String accountType) {
        List<Long> accountIds = jdbc.query("""
                SELECT a.id
                  FROM accounts a
                  JOIN account_types at ON at.id = a.account_type_id
                 WHERE at.code = ? AND a.currency_code = 'INR' AND a.wallet_id IS NULL
                """, (resultSet, rowNumber) -> resultSet.getLong("id"), accountType);
        if (accountIds.isEmpty()) {
            throw new IllegalStateException(accountType + " account is missing");
        }
        return accountIds.getFirst();
    }

    private List<AccountSnapshot> lockAccounts(long firstAccountId, long secondAccountId) {
        List<AccountSnapshot> accounts = jdbc.query("""
                SELECT a.id AS account_id, a.wallet_id, w.user_id,
                       a.balance_paise, a.account_status
                  FROM accounts a
                  LEFT JOIN wallets w ON w.id = a.wallet_id
                 WHERE a.id IN (?, ?)
                 ORDER BY a.id
                 FOR UPDATE OF a
                """, (resultSet, rowNumber) -> new AccountSnapshot(
                resultSet.getLong("account_id"),
                resultSet.getObject("wallet_id", Long.class),
                resultSet.getObject("user_id", Long.class),
                resultSet.getLong("balance_paise"),
                resultSet.getString("account_status")),
                firstAccountId, secondAccountId);
        if (accounts.size() != 2) {
            throw new NoSuchElementException("One or more transfer accounts do not exist");
        }
        return accounts;
    }

    private AccountSnapshot findLockedAccount(List<AccountSnapshot> accounts, long accountId) {
        return accounts.stream()
                .filter(account -> account.accountId() == accountId)
                .findFirst()
                .orElseThrow(() -> new NoSuchElementException("Transfer account does not exist"));
    }

    private WalletAccount asWalletAccount(AccountSnapshot account) {
        if (account.walletId() == null || account.userId() == null) {
            throw new IllegalStateException("Expected a user wallet account");
        }
        return new WalletAccount(account.walletId(), account.userId(), account.accountId(),
                account.balancePaise(), account.status());
    }

    private record RiskRule(String code, BigDecimal threshold, long windowSeconds, String action) {
    }

    private record AccountSnapshot(long accountId, Long walletId, Long userId,
                                   long balancePaise, String status) {
    }

    private record WalletAccount(long walletId, long userId, long accountId, long balancePaise,
                                 String status) {
    }

    private record OriginalTransfer(long id, String type, String status, long fromAccountId,
                                    long toAccountId, long amountPaise, String currency,
                                    long initiatedByUserId, OffsetDateTime createdAt) {
    }

    private record CreatedTransfer(long id, OffsetDateTime createdAt) {
    }
}
