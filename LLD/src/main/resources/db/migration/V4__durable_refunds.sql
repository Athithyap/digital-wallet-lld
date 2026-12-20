-- Durable refunds (step 9). A refund is REQUESTED in the same transaction that marks a top-up FAILED
-- after the gateway took the money (late capture, or CREDIT_FAILED). The gateway call happens after
-- commit; if it fails or the app crashes, RefundRetrier finds the row here and tries again.
--
-- refund_status:      NULL (no refund owed) | PENDING (owed, not confirmed) | DONE | MANUAL (gave up, needs a human)
-- refund_attempts:    gateway calls started so far (counted when claimed, so a crash mid-call still counts)
-- refund_next_attempt_at: when the row is next due. Claiming a row pushes this forward by a lease, so a
--                     second worker can't pick it up while the first is talking to the gateway.
ALTER TABLE transactions
    ADD COLUMN refund_status          VARCHAR(20),
    ADD COLUMN refund_requested_at    TIMESTAMPTZ,
    ADD COLUMN refund_completed_at    TIMESTAMPTZ,
    ADD COLUMN refund_attempts        INT NOT NULL DEFAULT 0,
    ADD COLUMN refund_next_attempt_at TIMESTAMPTZ,
    ADD CONSTRAINT ck_transactions_refund_status
        CHECK (refund_status IS NULL OR refund_status IN ('PENDING', 'DONE', 'MANUAL')),
    -- Only a FAILED top-up can owe a refund: a SUCCESS that is also refunded would be paying twice.
    ADD CONSTRAINT ck_transactions_refund_only_failed_topup
        CHECK (refund_status IS NULL OR (type = 'TOPUP' AND status = 'FAILED')),
    ADD CONSTRAINT ck_transactions_refund_requested
        CHECK ((refund_status IS NULL) = (refund_requested_at IS NULL)),
    ADD CONSTRAINT ck_transactions_refund_done_has_time
        CHECK ((refund_status = 'DONE') = (refund_completed_at IS NOT NULL)),
    ADD CONSTRAINT ck_transactions_refund_attempts_non_negative
        CHECK (refund_attempts >= 0);

-- The retrier's query: due refunds, oldest due first. Tiny, because almost no row ever owes a refund.
CREATE INDEX ix_transactions_refund_due ON transactions (refund_next_attempt_at) WHERE refund_status = 'PENDING';
