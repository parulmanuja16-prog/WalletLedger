CREATE TABLE job_locks (
    job_name VARCHAR(100) PRIMARY KEY
);

INSERT INTO job_locks (job_name)
VALUES ('ledger_reconciliation');

CREATE TABLE reconciliation_runs (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    job_name VARCHAR(100) NOT NULL REFERENCES job_locks (job_name),
    started_at TIMESTAMPTZ NOT NULL,
    ended_at TIMESTAMPTZ,
    status VARCHAR(20) NOT NULL CHECK (status IN ('running', 'completed', 'failed')),
    problem_count BIGINT NOT NULL DEFAULT 0,
    global_balance_problem_count BIGINT NOT NULL DEFAULT 0,
    transfer_balance_problem_count BIGINT NOT NULL DEFAULT 0,
    stored_balance_problem_count BIGINT NOT NULL DEFAULT 0,
    overdraft_problem_count BIGINT NOT NULL DEFAULT 0,
    orphan_problem_count BIGINT NOT NULL DEFAULT 0,
    CONSTRAINT reconciliation_runs_time_check
        CHECK (ended_at IS NULL OR ended_at >= started_at)
);

CREATE INDEX reconciliation_runs_started_idx
    ON reconciliation_runs (started_at DESC, id DESC);

CREATE TABLE reconciliation_problems (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    run_id BIGINT NOT NULL REFERENCES reconciliation_runs (id) ON DELETE CASCADE,
    check_name VARCHAR(50) NOT NULL CHECK (check_name IN (
        'global_balance',
        'transfer_balance',
        'stored_balance',
        'overdraft',
        'orphan_transfer',
        'orphan_entry'
    )),
    entity_id VARCHAR(100) NOT NULL,
    expected TEXT NOT NULL,
    actual TEXT NOT NULL,
    CONSTRAINT reconciliation_problems_run_check_entity_unique
        UNIQUE (run_id, check_name, entity_id)
);
