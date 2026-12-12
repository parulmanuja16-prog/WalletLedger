package com.airtribe.payment.WalletLedger.service;

import com.airtribe.payment.WalletLedger.dto.CreateWalletRequest;
import com.airtribe.payment.WalletLedger.dto.WalletBalanceResponse;
import com.airtribe.payment.WalletLedger.dto.WalletStatementEntry;
import com.airtribe.payment.WalletLedger.dto.WalletStatementResponse;
import com.airtribe.payment.WalletLedger.dto.WalletStatementCursorResponse;
import com.airtribe.payment.WalletLedger.dto.WalletResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Base64;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;

@Service
public class WalletService {
    private final JdbcTemplate jdbc;

    public WalletService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Transactional
    public WalletResponse createWallet(long userId, CreateWalletRequest request) {
        Boolean userExists = jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM users WHERE id = ?)",
                Boolean.class, userId);
        if (!Boolean.TRUE.equals(userExists)) {
            throw new NoSuchElementException("User " + userId + " does not exist");
        }

        CreatedWallet createdWallet = Objects.requireNonNull(jdbc.queryForObject("""
                INSERT INTO wallets (user_id, wallet_name)
                VALUES (?, ?)
                RETURNING id, user_id, wallet_name, currency_code, created_at
                """, (resultSet, rowNumber) -> new CreatedWallet(
                resultSet.getLong("id"),
                resultSet.getLong("user_id"),
                resultSet.getString("wallet_name"),
                resultSet.getString("currency_code").trim(),
                resultSet.getObject("created_at", java.time.OffsetDateTime.class)),
                userId, request.walletName()));

        Long accountId = jdbc.queryForObject("""
                INSERT INTO accounts (wallet_id, account_type_id)
                SELECT ?, id
                FROM account_types
                WHERE code = 'USER_WALLET'
                RETURNING id
                """, Long.class, createdWallet.id());
        if (accountId == null) {
            throw new IllegalStateException("USER_WALLET account type is missing");
        }

        WalletResponse wallet = new WalletResponse(createdWallet.id(), createdWallet.userId(),
                createdWallet.walletName(), createdWallet.currencyCode(), accountId, createdWallet.createdAt());
        return wallet;
    }

    public WalletBalanceResponse getBalance(long walletId) {
        List<WalletBalanceResponse> balances = jdbc.query("""
                SELECT a.balance_paise, w.currency_code
                  FROM wallets w
                  JOIN accounts a ON a.wallet_id = w.id
                  JOIN account_types at ON at.id = a.account_type_id
                 WHERE w.id = ? AND at.code = 'USER_WALLET'
                """, (resultSet, rowNumber) -> new WalletBalanceResponse(
                resultSet.getLong("balance_paise"),
                resultSet.getString("currency_code").trim()),
                walletId);
        if (balances.isEmpty()) {
            throw new NoSuchElementException("Wallet " + walletId + " does not exist");
        }
        return balances.getFirst();
    }

    public WalletStatementResponse getStatement(long walletId, int page, int size) {
        if (page < 0 || size < 1) {
            throw new IllegalArgumentException("Page must be non-negative and size must be positive");
        }

        List<Long> accountIds = jdbc.query("""
                SELECT a.id
                  FROM wallets w
                  JOIN accounts a ON a.wallet_id = w.id
                  JOIN account_types at ON at.id = a.account_type_id
                 WHERE w.id = ? AND at.code = 'USER_WALLET'
                """, (resultSet, rowNumber) -> resultSet.getLong("id"), walletId);
        if (accountIds.isEmpty()) {
            throw new NoSuchElementException("Wallet " + walletId + " does not exist");
        }

        long accountId = accountIds.getFirst();
        Long totalElements = jdbc.queryForObject(
                "SELECT COUNT(*) FROM ledger_entries WHERE account_id = ?",
                Long.class, accountId);
        long total = Objects.requireNonNull(totalElements);
        long offset = (long) page * size;
        List<WalletStatementEntry> entries = jdbc.query("""
                SELECT le.id, le.transfer_id, le.direction, le.amount_paise, le.created_at,
                       tt.code AS transfer_type, ts.code AS transfer_status
                  FROM ledger_entries le
                  JOIN transfers t ON t.id = le.transfer_id
                  JOIN transfer_types tt ON tt.id = t.transfer_type_id
                  JOIN transfer_statuses ts ON ts.id = t.transfer_status_id
                 WHERE le.account_id = ?
                 ORDER BY le.created_at DESC, le.id DESC
                 LIMIT ? OFFSET ?
                """, (resultSet, rowNumber) -> new WalletStatementEntry(
                resultSet.getLong("id"),
                resultSet.getLong("transfer_id"),
                resultSet.getString("direction"),
                resultSet.getLong("amount_paise"),
                resultSet.getString("transfer_type"),
                resultSet.getString("transfer_status"),
                resultSet.getObject("created_at", java.time.OffsetDateTime.class)),
                accountId, size, offset);

        long totalPages = total / size + (total % size == 0 ? 0 : 1);
        return new WalletStatementResponse(entries, page, size, total, totalPages);
    }

    public WalletStatementCursorResponse getStatementCursor(long walletId, String cursor, int size) {
        if (size < 1 || size > 200) {
            throw new IllegalArgumentException("Size must be between 1 and 200");
        }

        Long accountId = findWalletAccountId(walletId);
        CursorPosition position = cursor == null || cursor.isBlank() ? null : decodeCursor(cursor);
        List<WalletStatementEntry> fetched;
        if (position == null) {
            fetched = jdbc.query("""
                    SELECT le.id, le.transfer_id, le.direction, le.amount_paise, le.created_at,
                           tt.code AS transfer_type, ts.code AS transfer_status
                      FROM ledger_entries le
                      JOIN transfers t ON t.id = le.transfer_id
                      JOIN transfer_types tt ON tt.id = t.transfer_type_id
                      JOIN transfer_statuses ts ON ts.id = t.transfer_status_id
                     WHERE le.account_id = ?
                     ORDER BY le.created_at DESC, le.id DESC
                     LIMIT ?
                    """, this::mapStatementEntry, accountId, size + 1);
        } else {
            fetched = jdbc.query("""
                    SELECT le.id, le.transfer_id, le.direction, le.amount_paise, le.created_at,
                           tt.code AS transfer_type, ts.code AS transfer_status
                      FROM ledger_entries le
                      JOIN transfers t ON t.id = le.transfer_id
                      JOIN transfer_types tt ON tt.id = t.transfer_type_id
                      JOIN transfer_statuses ts ON ts.id = t.transfer_status_id
                     WHERE le.account_id = ?
                       AND (le.created_at, le.id) < (?, ?)
                     ORDER BY le.created_at DESC, le.id DESC
                     LIMIT ?
                    """, this::mapStatementEntry, accountId,
                    position.createdAt(), position.entryId(), size + 1);
        }

        boolean hasNext = fetched.size() > size;
        List<WalletStatementEntry> entries = hasNext
                ? List.copyOf(fetched.subList(0, size))
                : List.copyOf(fetched);
        String nextCursor = hasNext ? encodeCursor(entries.getLast()) : null;
        return new WalletStatementCursorResponse(entries, size, nextCursor);
    }

    private Long findWalletAccountId(long walletId) {
        List<Long> accountIds = jdbc.query("""
                SELECT a.id
                  FROM wallets w
                  JOIN accounts a ON a.wallet_id = w.id
                  JOIN account_types at ON at.id = a.account_type_id
                 WHERE w.id = ? AND at.code = 'USER_WALLET'
                """, (resultSet, rowNumber) -> resultSet.getLong("id"), walletId);
        if (accountIds.isEmpty()) {
            throw new NoSuchElementException("Wallet " + walletId + " does not exist");
        }
        return accountIds.getFirst();
    }

    private WalletStatementEntry mapStatementEntry(
            java.sql.ResultSet resultSet, int rowNumber) throws java.sql.SQLException {
        return new WalletStatementEntry(
                resultSet.getLong("id"),
                resultSet.getLong("transfer_id"),
                resultSet.getString("direction"),
                resultSet.getLong("amount_paise"),
                resultSet.getString("transfer_type"),
                resultSet.getString("transfer_status"),
                resultSet.getObject("created_at", OffsetDateTime.class));
    }

    private String encodeCursor(WalletStatementEntry entry) {
        String value = entry.createdAt() + "|" + entry.id();
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private CursorPosition decodeCursor(String cursor) {
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            String[] parts = decoded.split("\\|", -1);
            if (parts.length != 2) {
                throw new IllegalArgumentException("Invalid statement cursor");
            }
            return new CursorPosition(OffsetDateTime.parse(parts[0]), Long.parseLong(parts[1]));
        } catch (IllegalArgumentException | java.time.DateTimeException exception) {
            throw new IllegalArgumentException("Invalid statement cursor", exception);
        }
    }

    private record CreatedWallet(long id, long userId, String walletName, String currencyCode,
                                 java.time.OffsetDateTime createdAt) {
    }

    private record CursorPosition(OffsetDateTime createdAt, long entryId) {
    }
}