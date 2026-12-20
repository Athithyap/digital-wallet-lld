-- Dev/test seed data. Only loaded when db/seed is in spring.flyway.locations (dev, test).
-- Repeatable (R__): re-runs if this file changes, so every insert is "skip if exists".
--
-- The seed_pin Flyway placeholder (dollar-brace syntax, used below) is filled from WALLET_SEED_PIN (all seeded users share it).
-- It sits inside $seedpin$...$seedpin$ (Postgres dollar quotes) so odd characters can't break
-- the SQL. PINs are hashed with pgcrypto's bcrypt ($2a$, cost 10), which
-- Spring Security's BCryptPasswordEncoder can verify.

CREATE EXTENSION IF NOT EXISTS pgcrypto;

-- Fail fast unless the PIN is exactly 6 digits. An unset env var reaches us as the literal
-- name of the env var in dollar-brace form, which fails this check.
-- (Never write the dollar-brace syntax in a comment: Flyway replaces placeholders in comments too.)
-- The spaces inside the dollar quotes (then btrim) are required: Flyway 11 does NOT replace a
-- placeholder that comes right after a dollar sign, so the quote tag must not touch it.
DO $guard$
BEGIN
    IF btrim($seedpin$ ${seed_pin} $seedpin$) !~ '^[0-9]{6}$' THEN
        RAISE EXCEPTION 'WALLET_SEED_PIN must be set to exactly 6 digits';
    END IF;
END
$guard$;

WITH seed (name, phone, email, kyc_status, status, balance_paise) AS (
    VALUES
        ('Asha Rao',   '9000000001', 'asha@example.com',  'VERIFIED', 'ACTIVE',   1000000::BIGINT), -- ₹10,000
        ('Ravi Kumar', '9000000002', 'ravi@example.com',  'VERIFIED', 'ACTIVE',    500000::BIGINT), -- ₹5,000
        ('Meera Iyer', '9000000003', 'meera@example.com', 'PENDING',  'ACTIVE',    100000::BIGINT), -- ₹1,000, KYC pending
        ('Kabir Shah', '9000000004', 'kabir@example.com', 'VERIFIED', 'INACTIVE',  200000::BIGINT)  -- ₹2,000, inactive
),
new_users AS (
    INSERT INTO users (name, phone, email, pin_hash, kyc_status, status)
    SELECT name, phone, email, crypt(btrim($seedpin$ ${seed_pin} $seedpin$), gen_salt('bf', 10)), kyc_status, status
    FROM seed
    ON CONFLICT (phone) DO NOTHING
    RETURNING id, phone
),
new_wallets AS (
    INSERT INTO wallets (user_id, balance_paise)
    SELECT u.id, s.balance_paise
    FROM new_users u JOIN seed s USING (phone)
    RETURNING id, user_id, balance_paise
),
-- Opening balances are real transactions + ledger entries, so
-- "balance = SUM(ledger_entries)" is true from the very first row.
new_transactions AS (
    INSERT INTO transactions (type, status, to_wallet_id, amount_paise, initiated_by,
                              idempotency_key, request_hash, completed_at)
    SELECT 'SEED', 'SUCCESS', w.id, w.balance_paise, w.user_id,
           'seed-wallet-' || w.id,
           encode(sha256(convert_to('SEED:' || w.id || ':' || w.balance_paise, 'UTF8')), 'hex'),
           now()
    FROM new_wallets w
    WHERE w.balance_paise > 0
    RETURNING id, to_wallet_id, amount_paise
)
INSERT INTO ledger_entries (transaction_id, wallet_id, amount_paise, balance_after_paise)
SELECT id, to_wallet_id, amount_paise, amount_paise
FROM new_transactions;
