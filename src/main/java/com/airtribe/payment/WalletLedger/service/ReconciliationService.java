package com.airtribe.payment.WalletLedger.service;

import com.airtribe.payment.WalletLedger.dto.ReconciliationCounts;
import com.airtribe.payment.WalletLedger.dto.ReconciliationProblem;
import com.airtribe.payment.WalletLedger.dto.ReconciliationRunResponse;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.NoSuchElementException;

@Service
public class ReconciliationService {
    private static final String JOB_NAME = "ledger_reconciliation";
    private static final String LOCK_SQL = """
            SELECT job_name
              FROM job_locks
             WHERE job_name = ?
             FOR UPDATE NOWAIT
            """;
    private static final String INSERT_PROBLEM_SQL = """
            INSERT INTO reconciliation_problems (run_id, check_name, entity_id, expected, actual)
            VALUES (?, ?, ?, ?, ?)
            """;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public ReconciliationService(
            JdbcTemplate jdbc,
            PlatformTransactionManager transactionManager) {
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
        this.transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        this.transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public ReconciliationRunResponse runNow() {
        try {
            return transaction.execute(status -> reconcile());
        } catch (DataAccessException exception) {
            if (isLockUnavailable(exception)) {
                throw new ReconciliationAlreadyRunningException();
            }
            throw exception;
        }
    }

    public ReconciliationRunResponse getRun(long runId) {
        List<ReconciliationRunResponse> runs = jdbc.query("""
                SELECT id, started_at, ended_at, status, problem_count,
                       global_balance_problem_count, transfer_balance_problem_count,
                       stored_balance_problem_count, overdraft_problem_count,
                       orphan_problem_count
                  FROM reconciliation_runs
                 WHERE id = ?
                """, (resultSet, rowNumber) -> new ReconciliationRunResponse(
                resultSet.getLong("id"),
                resultSet.getObject("started_at", OffsetDateTime.class),
                resultSet.getObject("ended_at", OffsetDateTime.class),
                resultSet.getString("status"),
                new ReconciliationCounts(
                        resultSet.getLong("problem_count"),
                        resultSet.getLong("global_balance_problem_count"),
                        resultSet.getLong("transfer_balance_problem_count"),
                        resultSet.getLong("stored_balance_problem_count"),
                        resultSet.getLong("overdraft_problem_count"),
                        resultSet.getLong("orphan_problem_count")),
                List.of()), runId);

        if (runs.isEmpty()) {
            throw new NoSuchElementException("Reconciliation run " + runId + " does not exist");
        }

        List<ReconciliationProblem> problems = jdbc.query("""
                SELECT check_name, entity_id, expected, actual
                  FROM reconciliation_problems
                 WHERE run_id = ?
                 ORDER BY id
                """, (resultSet, rowNumber) -> new ReconciliationProblem(
                resultSet.getString("check_name"),
                resultSet.getString("entity_id"),
                resultSet.getString("expected"),
                resultSet.getString("actual")), runId);

        ReconciliationRunResponse run = runs.getFirst();
        return new ReconciliationRunResponse(run.runId(), run.startedAt(), run.endedAt(),
                run.status(), run.counts(), List.copyOf(problems));
    }

    private ReconciliationRunResponse reconcile() {
        jdbc.queryForObject(LOCK_SQL, String.class, JOB_NAME);
        RunStart run = jdbc.queryForObject("""
                INSERT INTO reconciliation_runs (job_name, started_at, status)
                VALUES (?, clock_timestamp(), 'running')
                RETURNING id, started_at
                """, (resultSet, rowNumber) -> new RunStart(
                resultSet.getLong("id"),
                resultSet.getObject("started_at", OffsetDateTime.class)),
                JOB_NAME);

        List<ReconciliationProblem> problems = new ArrayList<>();
        collectGlobalDebitCreditMismatch(problems);
        collectTransferImbalances(problems);
        collectStoredBalanceMismatches(problems);
        collectWalletOverdrafts(problems);
        collectOrphans(problems);
        saveProblems(run.id(), problems);

        ReconciliationCounts counts = countProblems(problems);
        jdbc.update("""
                UPDATE reconciliation_runs
                   SET ended_at = clock_timestamp(),
                       status = 'completed',
                       problem_count = ?,
                       global_balance_problem_count = ?,
                       transfer_balance_problem_count = ?,
                       stored_balance_problem_count = ?,
                       overdraft_problem_count = ?,
                       orphan_problem_count = ?
                 WHERE id = ?
                """, counts.total(), counts.globalBalance(), counts.transferBalance(),
                counts.storedBalance(), counts.overdraft(), counts.orphaned(), run.id());

        OffsetDateTime endedAt = jdbc.queryForObject(
                "SELECT ended_at FROM reconciliation_runs WHERE id = ?",
                OffsetDateTime.class, run.id());
        return new ReconciliationRunResponse(run.id(), run.startedAt(), endedAt,
                "completed", counts, List.copyOf(problems));
    }

    private void collectGlobalDebitCreditMismatch(List<ReconciliationProblem> problems) {
        problems.addAll(jdbc.query("""
                SELECT 'all' AS entity_id,
                       COALESCE(SUM(amount_paise) FILTER (WHERE direction = 'credit'), 0) AS expected,
                       COALESCE(SUM(amount_paise) FILTER (WHERE direction = 'debit'), 0) AS actual
                  FROM ledger_entries
                HAVING COALESCE(SUM(amount_paise) FILTER (WHERE direction = 'debit'), 0)
                    <> COALESCE(SUM(amount_paise) FILTER (WHERE direction = 'credit'), 0)
                """, (resultSet, rowNumber) -> problem("global_balance",
                resultSet.getString("entity_id"),
                resultSet.getBigDecimal("expected").toPlainString(),
                resultSet.getBigDecimal("actual").toPlainString())));
    }

    private void collectTransferImbalances(List<ReconciliationProblem> problems) {
        problems.addAll(jdbc.query("""
                SELECT transfer_id AS entity_id,
                       COALESCE(SUM(amount_paise) FILTER (WHERE direction = 'credit'), 0) AS expected,
                       COALESCE(SUM(amount_paise) FILTER (WHERE direction = 'debit'), 0) AS actual
                  FROM ledger_entries
                 GROUP BY transfer_id
                HAVING COALESCE(SUM(amount_paise) FILTER (WHERE direction = 'debit'), 0)
                    <> COALESCE(SUM(amount_paise) FILTER (WHERE direction = 'credit'), 0)
                """, (resultSet, rowNumber) -> problem("transfer_balance",
                resultSet.getString("entity_id"),
                resultSet.getBigDecimal("expected").toPlainString(),
                resultSet.getBigDecimal("actual").toPlainString())));
    }

    private void collectStoredBalanceMismatches(List<ReconciliationProblem> problems) {
        problems.addAll(jdbc.query("""
                SELECT a.id AS entity_id,
                       COALESCE(SUM(
                           CASE le.direction
                               WHEN 'credit' THEN le.amount_paise
                               ELSE -le.amount_paise
                           END
                       ), 0) AS expected,
                       a.balance_paise AS actual
                  FROM accounts a
                  LEFT JOIN ledger_entries le ON le.account_id = a.id
                 GROUP BY a.id, a.balance_paise
                HAVING a.balance_paise <> COALESCE(SUM(
                           CASE le.direction
                               WHEN 'credit' THEN le.amount_paise
                               ELSE -le.amount_paise
                           END
                       ), 0)
                """, (resultSet, rowNumber) -> problem("stored_balance",
                resultSet.getString("entity_id"),
                resultSet.getBigDecimal("expected").toPlainString(),
                resultSet.getBigDecimal("actual").toPlainString())));
    }

    private void collectWalletOverdrafts(List<ReconciliationProblem> problems) {
        problems.addAll(jdbc.query("""
                SELECT a.id AS entity_id,
                       0 AS expected,
                       COALESCE(SUM(
                           CASE le.direction
                               WHEN 'credit' THEN le.amount_paise
                               ELSE -le.amount_paise
                           END
                       ), 0) AS actual
                  FROM accounts a
                  JOIN account_types at ON at.id = a.account_type_id
                  LEFT JOIN ledger_entries le ON le.account_id = a.id
                 WHERE at.code = 'USER_WALLET'
                 GROUP BY a.id
                HAVING COALESCE(SUM(
                           CASE le.direction
                               WHEN 'credit' THEN le.amount_paise
                               ELSE -le.amount_paise
                           END
                       ), 0) < 0
                """, (resultSet, rowNumber) -> problem("overdraft",
                resultSet.getString("entity_id"),
                resultSet.getBigDecimal("expected").toPlainString(),
                resultSet.getBigDecimal("actual").toPlainString())));
    }

    private void collectOrphans(List<ReconciliationProblem> problems) {
        problems.addAll(jdbc.query("""
                SELECT t.id AS entity_id, 'at least 1' AS expected, '0' AS actual
                  FROM transfers t
                  LEFT JOIN ledger_entries le ON le.transfer_id = t.id
                 GROUP BY t.id
                HAVING COUNT(le.id) = 0
                """, (resultSet, rowNumber) -> problem("orphan_transfer",
                resultSet.getString("entity_id"),
                resultSet.getString("expected"),
                resultSet.getString("actual"))));
        problems.addAll(jdbc.query("""
                SELECT le.id AS entity_id, 'existing transfer' AS expected, 'missing transfer' AS actual
                  FROM ledger_entries le
                  LEFT JOIN transfers t ON t.id = le.transfer_id
                 WHERE t.id IS NULL
                """, (resultSet, rowNumber) -> problem("orphan_entry",
                resultSet.getString("entity_id"),
                resultSet.getString("expected"),
                resultSet.getString("actual"))));
    }

    private void saveProblems(long runId, List<ReconciliationProblem> problems) {
        if (problems.isEmpty()) {
            return;
        }
        jdbc.batchUpdate(INSERT_PROBLEM_SQL, problems, problems.size(),
                (statement, problem) -> setProblemParameters(statement, runId, problem));
    }

    private static void setProblemParameters(
            java.sql.PreparedStatement statement,
            long runId,
            ReconciliationProblem problem) throws SQLException {
        statement.setLong(1, runId);
        statement.setString(2, problem.check());
        statement.setString(3, problem.id());
        statement.setString(4, problem.expected());
        statement.setString(5, problem.actual());
    }

    private static ReconciliationCounts countProblems(List<ReconciliationProblem> problems) {
        long globalBalance = problems.stream().filter(problem -> "global_balance".equals(problem.check())).count();
        long transferBalance = problems.stream().filter(problem -> "transfer_balance".equals(problem.check())).count();
        long storedBalance = problems.stream().filter(problem -> "stored_balance".equals(problem.check())).count();
        long overdraft = problems.stream().filter(problem -> "overdraft".equals(problem.check())).count();
        long orphaned = problems.stream().filter(problem -> problem.check().startsWith("orphan_")).count();
        return new ReconciliationCounts(problems.size(), globalBalance, transferBalance,
                storedBalance, overdraft, orphaned);
    }

    private static ReconciliationProblem problem(
            String check, String id, String expected, String actual) {
        return new ReconciliationProblem(check, id, expected, actual);
    }

    private static boolean isLockUnavailable(Throwable exception) {
        for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sqlException && "55P03".equals(sqlException.getSQLState())) {
                return true;
            }
        }
        return false;
    }

    private record RunStart(long id, OffsetDateTime startedAt) {
    }
}
