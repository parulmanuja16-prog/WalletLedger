package com.airtribe.payment.WalletLedger.repository;

import com.airtribe.payment.WalletLedger.service.ParsedStatementQuestion;
import com.airtribe.payment.WalletLedger.service.StatementDataAccess;
import com.airtribe.payment.WalletLedger.service.StatementEvidence;
import com.airtribe.payment.WalletLedger.service.StatementQueryResult;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.List;

@Repository
public class JdbcStatementDataAccess implements StatementDataAccess {
    private final JdbcTemplate jdbc;

    public JdbcStatementDataAccess(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public boolean userExists(long userId) {
        Boolean exists = jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM users WHERE id = ?)",
                Boolean.class, userId);
        return Boolean.TRUE.equals(exists);
    }

    @Override
    public StatementQueryResult findResult(
            long userId,
            ParsedStatementQuestion question,
            OffsetDateTime fromInclusive,
            OffsetDateTime toExclusive) {
        String matchingQuery;
        Object[] arguments;
        switch (question.type()) {
            case 1 -> {
                matchingQuery = """
                SELECT le.id AS entry_id, le.transfer_id, le.account_id, le.amount_paise
                  FROM ledger_entries le
                  JOIN transfers t ON t.id = le.transfer_id
                  JOIN transfer_types tt ON tt.id = t.transfer_type_id
                  JOIN transfer_statuses ts ON ts.id = t.transfer_status_id
                  JOIN accounts destination_account ON destination_account.id = t.to_account_id
                  JOIN wallets destination_wallet ON destination_wallet.id = destination_account.wallet_id
                  JOIN users recipient ON recipient.id = destination_wallet.user_id
                 WHERE le.account_id = t.from_account_id
                   AND EXISTS (
                       SELECT 1
                         FROM accounts own_account
                         JOIN wallets own_wallet ON own_wallet.id = own_account.wallet_id
                        WHERE own_account.id = le.account_id
                          AND own_wallet.user_id = ?
                   )
                   AND lower(recipient.name) = lower(?)
                   AND tt.code = 'peer_transfer'
                   AND ts.code = 'completed'
                   AND t.created_at >= ?
                   AND t.created_at < ?
                """;
                arguments = new Object[]{userId, question.counterparty(), fromInclusive, toExclusive};
            }
            case 2 -> {
                matchingQuery = """
                SELECT le.id AS entry_id, le.transfer_id, le.account_id, le.amount_paise
                  FROM ledger_entries le
                  JOIN transfers t ON t.id = le.transfer_id
                  JOIN transfer_statuses ts ON ts.id = t.transfer_status_id
                 WHERE le.account_id = t.to_account_id
                   AND le.direction = 'credit'
                   AND EXISTS (
                       SELECT 1
                         FROM accounts own_account
                         JOIN wallets own_wallet ON own_wallet.id = own_account.wallet_id
                        WHERE own_account.id = le.account_id
                          AND own_wallet.user_id = ?
                   )
                   AND ts.code = 'completed'
                   AND t.created_at >= ?
                   AND t.created_at < ?
                """;
                arguments = new Object[]{userId, fromInclusive, toExclusive};
            }
            case 3, 4 -> {
                matchingQuery = """
                SELECT le.id AS entry_id, le.transfer_id, le.account_id, le.amount_paise
                  FROM ledger_entries le
                  JOIN transfers t ON t.id = le.transfer_id
                  JOIN transfer_statuses ts ON ts.id = t.transfer_status_id
                 WHERE EXISTS (
                       SELECT 1
                         FROM accounts own_account
                         JOIN wallets own_wallet ON own_wallet.id = own_account.wallet_id
                        WHERE own_account.id = le.account_id
                          AND own_wallet.user_id = ?
                   )
                   AND ts.code IN ('completed', 'reversed')
                   AND t.created_at >= ?
                   AND t.created_at < ?
                """;
                arguments = new Object[]{userId, fromInclusive, toExclusive};
            }
            default -> throw new IllegalArgumentException("Unsupported statement question type");
        }

        Long amountPaise = null;
        Long transferCount = null;
        List<StatementEvidence> evidence;
        if (question.type() == 1 || question.type() == 2) {
            amountPaise = jdbc.queryForObject(
                    "SELECT COALESCE(SUM(amount_paise), 0) FROM (" + matchingQuery + ") matching",
                    Long.class, arguments);
            evidence = queryEvidence(matchingQuery, arguments, null);
        } else if (question.type() == 3) {
            amountPaise = jdbc.queryForObject(
                    "SELECT MAX(amount_paise) FROM (" + matchingQuery + ") matching",
                    Long.class, arguments);
            evidence = amountPaise == null
                    ? List.of()
                    : queryEvidence(matchingQuery, arguments, amountPaise);
        } else {
            transferCount = jdbc.queryForObject(
                    "SELECT COUNT(DISTINCT transfer_id) FROM (" + matchingQuery + ") matching",
                    Long.class, arguments);
            evidence = queryEvidence(matchingQuery, arguments, null);
        }
        return new StatementQueryResult(amountPaise, transferCount, evidence);
    }

    private List<StatementEvidence> queryEvidence(
            String matchingQuery,
            Object[] arguments,
            Long amountFilter) {
        String sql = "SELECT entry_id, transfer_id, account_id, amount_paise FROM ("
                + matchingQuery + ") matching"
                + (amountFilter == null ? "" : " WHERE amount_paise = ?")
                + " ORDER BY transfer_id, entry_id";
        Object[] queryArguments;
        if (amountFilter == null) {
            queryArguments = arguments;
        } else {
            queryArguments = java.util.Arrays.copyOf(arguments, arguments.length + 1);
            queryArguments[arguments.length] = amountFilter;
        }
        return jdbc.query(sql, (resultSet, rowNumber) -> new StatementEvidence(
                resultSet.getLong("entry_id"),
                resultSet.getLong("transfer_id"),
                resultSet.getLong("account_id"),
                resultSet.getLong("amount_paise")), queryArguments);
    }

    @Override
    public long saveAnswer(
            long userId,
            String question,
            int questionType,
            String answer,
            Long amountPaise,
            Long transferCount,
            List<StatementEvidence> evidence) {
        Long queryId = jdbc.queryForObject("""
                INSERT INTO statement_qa_queries (
                    user_id, question, question_type, answer, amount_paise, transfer_count
                )
                VALUES (?, ?, ?, ?, ?, ?)
                RETURNING id
                """, Long.class, userId, question, questionType, answer, amountPaise, transferCount);
        if (queryId == null) {
            throw new IllegalStateException("Statement query could not be saved");
        }

        if (evidence.isEmpty()) {
            return queryId;
        }

        jdbc.batchUpdate("""
                INSERT INTO statement_qa_query_entries (
                    statement_query_id, user_id, ledger_entry_id, account_id
                )
                VALUES (?, ?, ?, ?)
                """, evidence, evidence.size(), (PreparedStatement statement, StatementEvidence item) -> {
            try {
                statement.setLong(1, queryId);
                statement.setLong(2, userId);
                statement.setLong(3, item.ledgerEntryId());
                statement.setLong(4, item.accountId());
            } catch (SQLException exception) {
                throw new IllegalStateException("Could not bind statement evidence", exception);
            }
        });
        return queryId;
    }
}
