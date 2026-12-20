-- V1: core schema. Money is BIGINT paise. Timestamps are TIMESTAMPTZ.
-- Every constraint has a name so errors (and tests) can say exactly which rule was broken.

CREATE TABLE users (
    id            BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    name          VARCHAR(100) NOT NULL,
    phone         VARCHAR(15)  NOT NULL,
    email         VARCHAR(255),
    password_hash VARCHAR(100) NOT NULL,
    kyc_status    VARCHAR(20)  NOT NULL,
    status        VARCHAR(20)  NOT NULL,
    created_at    TIMESTAMPTZ  NOT NULL DEFAULT now(),

    CONSTRAINT uk_users_phone      UNIQUE (phone),
    CONSTRAINT uk_users_email      UNIQUE (email),
    CONSTRAINT ck_users_kyc_status CHECK (kyc_status IN ('PENDING', 'VERIFIED', 'REJECTED')),
    CONSTRAINT ck_users_status     CHECK (status IN ('ACTIVE', 'INACTIVE', 'CLOSED'))
);

CREATE TABLE wallets (
    id            BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id       BIGINT      NOT NULL,
    balance_paise BIGINT      NOT NULL DEFAULT 0,
    currency      CHAR(3)     NOT NULL DEFAULT 'INR',
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT fk_wallets_user                 FOREIGN KEY (user_id) REFERENCES users (id),
    CONSTRAINT uk_wallets_user                 UNIQUE (user_id),            -- one wallet per user
    CONSTRAINT ck_wallets_balance_non_negative CHECK (balance_paise >= 0),  -- never overdrawn
    CONSTRAINT ck_wallets_currency             CHECK (currency = 'INR')
);

-- One row per request (transfer / top-up / seed), including FAILED ones.
CREATE TABLE transactions (
    id              BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    type            VARCHAR(20) NOT NULL,
    status          VARCHAR(20) NOT NULL,
    from_wallet_id  BIGINT,                 -- NULL for TOPUP and SEED
    to_wallet_id    BIGINT      NOT NULL,
    amount_paise    BIGINT      NOT NULL,
    initiated_by    BIGINT      NOT NULL,
    idempotency_key VARCHAR(64) NOT NULL,
    request_hash    CHAR(64)    NOT NULL,   -- SHA-256 hex of the request body
    failure_reason  VARCHAR(40),
    created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
    completed_at    TIMESTAMPTZ,

    CONSTRAINT fk_transactions_from_wallet  FOREIGN KEY (from_wallet_id) REFERENCES wallets (id),
    CONSTRAINT fk_transactions_to_wallet    FOREIGN KEY (to_wallet_id)   REFERENCES wallets (id),
    CONSTRAINT fk_transactions_initiated_by FOREIGN KEY (initiated_by)   REFERENCES users (id),
    CONSTRAINT ck_transactions_type         CHECK (type IN ('TRANSFER', 'TOPUP', 'SEED')),
    CONSTRAINT ck_transactions_status       CHECK (status IN ('PENDING', 'SUCCESS', 'FAILED')),
    CONSTRAINT ck_transactions_amount_positive CHECK (amount_paise > 0),
    -- only transfers have a sender
    CONSTRAINT ck_transactions_from_wallet  CHECK ((type = 'TRANSFER') = (from_wallet_id IS NOT NULL)),
    CONSTRAINT ck_transactions_not_self     CHECK (from_wallet_id IS NULL OR from_wallet_id <> to_wallet_id),
    -- a FAILED row must say why; other rows must not
    CONSTRAINT ck_transactions_failure_reason CHECK ((status = 'FAILED') = (failure_reason IS NOT NULL)),
    -- the same user can never reuse a key; different users may pick the same key
    CONSTRAINT uk_transactions_idempotency  UNIQUE (initiated_by, idempotency_key)
);

-- One row per wallet whose balance changed. Signed: negative = debit, positive = credit.
CREATE TABLE ledger_entries (
    id                  BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    transaction_id      BIGINT      NOT NULL,
    wallet_id           BIGINT      NOT NULL,
    amount_paise        BIGINT      NOT NULL,
    balance_after_paise BIGINT      NOT NULL,
    created_at          TIMESTAMPTZ NOT NULL DEFAULT now(),

    CONSTRAINT fk_ledger_transaction           FOREIGN KEY (transaction_id) REFERENCES transactions (id),
    CONSTRAINT fk_ledger_wallet                FOREIGN KEY (wallet_id)      REFERENCES wallets (id),
    CONSTRAINT ck_ledger_amount_non_zero       CHECK (amount_paise <> 0),
    CONSTRAINT ck_ledger_balance_after_non_negative CHECK (balance_after_paise >= 0),
    -- a transaction touches each wallet at most once (stops a double-credit bug)
    CONSTRAINT uk_ledger_transaction_wallet    UNIQUE (transaction_id, wallet_id)
);

-- History: "my entries, newest first" (keyset pagination on id).
CREATE INDEX ix_ledger_wallet_id ON ledger_entries (wallet_id, id DESC);
