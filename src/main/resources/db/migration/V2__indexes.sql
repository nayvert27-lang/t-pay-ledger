-- Paginated history: WHERE account_id = ? ORDER BY created_at DESC, transaction_id DESC LIMIT ? OFFSET ?
-- is served by an index-ordered scan with no sort step.
CREATE INDEX ix_ledger_entries_account_history
    ON ledger_entries (account_id, created_at DESC, transaction_id DESC);

CREATE INDEX ix_ledger_entries_transaction ON ledger_entries (transaction_id);

-- Exactly-once at the database level, independent of Redis.
CREATE UNIQUE INDEX ux_transactions_initiator_idem
    ON transactions (initiator_id, idempotency_key)
    WHERE idempotency_key IS NOT NULL;

-- Fraud alerts have no ledger entries, so they are fetched from transactions directly.
CREATE INDEX ix_transactions_alerts
    ON transactions (from_account_id, created_at DESC, id DESC)
    WHERE type = 'FRAUD_ALERT';

-- The outbox poller only ever looks at pending rows, in creation order.
CREATE INDEX ix_outbox_pending ON outbox_events (created_at) WHERE status = 'PENDING';
