-- V3: the timeout sweeper looks for "PENDING and older than 60s" every few seconds.
-- A partial index only contains PENDING rows, so it stays tiny however many finished rows exist.
CREATE INDEX ix_transactions_pending_created_at ON transactions (created_at) WHERE status = 'PENDING';
