# Digital Wallet — Design

The original LLD notes are in [`docs/original-design.md`](docs/original-design.md). This
file is the fixed design. Every change from the original is listed in
[Changes from the original](#changes-from-the-original) and explained in the
[decisions log](#decisions-log).

**Stack:** Java 21, Spring Boot 3.5.x, Spring MVC on virtual threads, Spring Data JPA
(Hibernate), Flyway, PostgreSQL, Testcontainers.

---

## 1. Scope

| # | Feature | In scope |
|---|---|---|
| F1 | Log in (phone + 6-digit PIN, returns a token) | yes |
| F2 | View my balance | yes |
| F3 | Send money to another user (by phone number) | yes |
| F4 | Top up my wallet (simulated, no real gateway) | yes |
| F5 | Browse my history (paginated) | yes |
| F6 | Notify both users after a transfer | yes (logged, not a real push) |
| — | Sign-up, OTP, multi-currency, transfer limits, refunds on customer request | no (top-up cap and automatic refunds were added in steps 8–9) |

**Rules that must always hold (invariants):**

1. A wallet balance is never negative. Enforced by the database (`CHECK`), not only by Java.
2. A wallet's balance always equals the sum of its ledger entries.
3. Every transfer moves money atomically: both wallets change, or neither does.
4. The same `Idempotency-Key` from the same user never moves money twice.
5. A user can only see and move their own money.

---

## 2. Entities

All money is `BIGINT` paise (₹1 = 100 paise). All timestamps are `TIMESTAMPTZ` (`Instant` in Java).

### `users`

| Column | Type | Notes |
|---|---|---|
| `id` | `BIGINT` identity, PK | |
| `name` | `VARCHAR(100)` NOT NULL | |
| `phone` | `VARCHAR(15)` NOT NULL, UNIQUE | Login id, and how others find you to send money |
| `email` | `VARCHAR(255)` UNIQUE | |
| `pin_hash` | `VARCHAR(100)` NOT NULL | BCrypt of the 6-digit PIN (V2 renamed it from `password_hash`) |
| `failed_pin_attempts` | `INTEGER` NOT NULL DEFAULT 0, `CHECK (>= 0)` | Wrong PINs in the current window |
| `locked_until` | `TIMESTAMPTZ` NULL | Set when attempts reach the limit; NULL = not locked |
| `kyc_status` | `VARCHAR(20)` NOT NULL | `PENDING` / `VERIFIED` / `REJECTED` |
| `status` | `VARCHAR(20)` NOT NULL | `ACTIVE` / `INACTIVE` / `CLOSED` |
| `created_at` | `TIMESTAMPTZ` NOT NULL | |

Dropped from the original: **PAN** and **address** — no feature reads them, and storing a
PAN in plain text is a liability (see D11).

### `wallets`

| Column | Type | Notes |
|---|---|---|
| `id` | `BIGINT` identity, PK | |
| `user_id` | `BIGINT` NOT NULL, **UNIQUE**, FK → users | UNIQUE enforces "one wallet per user" |
| `balance_paise` | `BIGINT` NOT NULL, `CHECK (balance_paise >= 0)` | Cached balance; source of truth is the ledger |
| `currency` | `CHAR(3)` NOT NULL, `CHECK (currency = 'INR')` | Single currency for now |
| `updated_at` | `TIMESTAMPTZ` NOT NULL | |

### `transactions` (Java class: `WalletTransaction`, to avoid confusion with `@Transactional`)

One row per **request** (a transfer or a top-up), including failed ones.

| Column | Type | Notes |
|---|---|---|
| `id` | `BIGINT` identity, PK | |
| `type` | `VARCHAR(20)` NOT NULL | `TRANSFER` / `TOPUP` / `SEED` |
| `status` | `VARCHAR(20)` NOT NULL | `SUCCESS` / `FAILED` (`PENDING` only from step 8, top-ups only) |
| `from_wallet_id` | `BIGINT` NULL, FK → wallets | NULL for `TOPUP` and `SEED` |
| `to_wallet_id` | `BIGINT` NOT NULL, FK → wallets | |
| `amount_paise` | `BIGINT` NOT NULL, `CHECK (amount_paise > 0)` | |
| `initiated_by` | `BIGINT` NOT NULL, FK → users | |
| `idempotency_key` | `VARCHAR(64)` NOT NULL | From the `Idempotency-Key` header |
| `request_hash` | `CHAR(64)` NOT NULL | SHA-256 of the request as sent: `TRANSFER\|<toPhone>\|<amountPaise>`. Same key with a different hash means 422 |
| `failure_reason` | `VARCHAR(40)` NULL | e.g. `INSUFFICIENT_FUNDS` |
| `created_at` | `TIMESTAMPTZ` NOT NULL | |
| `completed_at` | `TIMESTAMPTZ` NULL | |
| `refund_status` | `VARCHAR(20)` NULL | Step 9. NULL = nothing owed; `PENDING` (owed, not confirmed) / `DONE` / `MANUAL` (gave up, a person must look) |
| `refund_requested_at` | `TIMESTAMPTZ` NULL | Set in the same transaction that made the top-up `FAILED` |
| `refund_completed_at` | `TIMESTAMPTZ` NULL | Set when the gateway confirmed the refund |
| `refund_attempts` | `INT` NOT NULL DEFAULT 0 | Gateway calls started (counted at claim time, so a crash mid-call still counts) |
| `refund_next_attempt_at` | `TIMESTAMPTZ` NULL | When the refund is next due; claiming pushes it forward by a lease |

Refund constraints (V4): only a `FAILED` `TOPUP` can owe a refund; `refund_requested_at` set iff `refund_status` set;
`refund_completed_at` set iff `DONE`. Partial index `ix_transactions_refund_due (refund_next_attempt_at) WHERE refund_status = 'PENDING'`.

Constraints: `UNIQUE (initiated_by, idempotency_key)`; `CHECK (from_wallet_id IS NULL OR from_wallet_id <> to_wallet_id)`; only `TRANSFER` rows have a `from_wallet_id`; `failure_reason` is set if and only if `status = FAILED`; `type`/`status` limited to the listed values.

### `ledger_entries`

One row per **wallet whose balance changed**. Written only for successful money movement.

| Column | Type | Notes |
|---|---|---|
| `id` | `BIGINT` identity, PK | |
| `transaction_id` | `BIGINT` NOT NULL, FK → transactions | |
| `wallet_id` | `BIGINT` NOT NULL, FK → wallets | |
| `amount_paise` | `BIGINT` NOT NULL, `CHECK (amount_paise <> 0)` | Signed: negative = debit, positive = credit |
| `balance_after_paise` | `BIGINT` NOT NULL | Balance right after this entry — makes history and audits easy |
| `created_at` | `TIMESTAMPTZ` NOT NULL | |

Constraints: `UNIQUE (transaction_id, wallet_id)` (a transaction touches a wallet at most once), `CHECK (balance_after_paise >= 0)`.
Index: `(wallet_id, id DESC)` for history.

Every constraint is **named** (`ck_wallets_balance_non_negative`, `uk_transactions_idempotency`, …) so an error says exactly which rule broke.

A transfer of ₹50 from A to B writes **two** entries: A `-5000`, B `+5000` (they sum to 0).
A top-up writes **one** entry: `+amount`. Seeded balances are written as `SEED` transactions
so invariant 2 holds from the first row.

```
users 1──1 wallets 1──* ledger_entries *──1 transactions
```

---

## 3. APIs

Every endpoint except login needs `Authorization: Bearer <token>`. The user is **always**
taken from the token, never from the URL or body. Errors use RFC 7807 `ProblemDetail`
(built into Spring, no extra dependency) with a stable `code` field.

| Method | Path | Purpose |
|---|---|---|
| `POST` | `/api/auth/login` | Phone + PIN → access token |
| `GET` | `/api/me/wallet` | My balance |
| `POST` | `/api/me/transfers` | Send money (needs `Idempotency-Key`) |
| `POST` | `/api/me/topups` | Top up (needs `Idempotency-Key`) |
| `GET` | `/api/me/topups/{id}` | Poll one of my top-ups |
| `GET` | `/api/me/history?limit=20&cursor=…` | My ledger, newest first |

### `POST /api/auth/login`

```json
// request
{ "phone": "9000000001", "pin": "123456" }
// 200
{ "accessToken": "eyJ…", "tokenType": "Bearer", "expiresInSeconds": 900 }
```
| Case | Response |
|---|---|
| Phone not 10 digits or PIN not 6 digits | `400 VALIDATION_FAILED` (the PIN is never echoed) |
| Unknown phone **or** wrong PIN | `401 INVALID_CREDENTIALS`: identical body, and the same bcrypt work for both |
| Locked (5 wrong PINs; resets after 15 min) | `429 TOO_MANY_ATTEMPTS` + `Retry-After` header. The PIN is not checked at all |
| Right PIN, account `INACTIVE`/`CLOSED` | `403 ACCOUNT_INACTIVE`. Status is only revealed after a correct PIN |
| Right PIN, account `ACTIVE` (any KYC) | `200` + token |

The token holds identity only: `sub` = user id, `iss`, `iat`, `exp`, HS256. Permissions
(active? KYC verified?) are re-checked against the DB on every request (D19). Token lifetime,
lockout limit and lockout duration are config: `15m` / `5` / `15m` are starting defaults,
not measured numbers.

**Who can do what:**

| Account | Log in | View wallet/history | Send money |
|---|---|---|---|
| `ACTIVE` + `VERIFIED` | yes | yes | yes |
| `ACTIVE` + `PENDING`/`REJECTED` KYC | yes | yes | **no**: `403 KYC_NOT_VERIFIED` |
| `INACTIVE` / `CLOSED` | **no**: `403 ACCOUNT_INACTIVE` | no (old tokens get `403` too) | no |

### `GET /api/me/wallet`

```json
{ "walletId": 1, "balancePaise": 150000, "currency": "INR" }
```

### `POST /api/me/transfers`

Header: `Idempotency-Key: <uuid>` (required).

```json
// request
{ "toPhone": "9000000002", "amountPaise": 5000 }
// 201 first time. A retry with the same key gets the SAME status and body, plus header Idempotent-Replayed: true
{ "transactionId": 42, "status": "SUCCESS", "amountPaise": 5000,
  "toName": "Ravi K.", "balanceAfterPaise": 145000, "createdAt": "2026-12-19T09:00:00Z" }
```

The receiver's phone is never echoed back; only their short name (D21).

Checks run in this order, and **all of them run before any money is touched**:

| # | Case | Response | Stored? |
|---|---|---|---|
| 1 | `amountPaise` missing or `<= 0`, `toPhone` not 10 digits | `400 VALIDATION_FAILED` | no |
| 2 | Missing/invalid `Idempotency-Key` | `400 IDEMPOTENCY_KEY_REQUIRED` | no |
| 3 | Receiver not found | `404 RECEIVER_NOT_FOUND` | no |
| 4 | `toPhone` is me | `400 SELF_TRANSFER` | no |
| 5 | Sender not `ACTIVE` | `403 ACCOUNT_INACTIVE` | no |
| 5 | Sender KYC not `VERIFIED` | `403 KYC_NOT_VERIFIED` | no |
| 6 | Receiver not `ACTIVE` | `403 RECEIVER_NOT_ALLOWED` | no |
| 7 | Not enough balance | `422 INSUFFICIENT_FUNDS` (body includes `transactionId`) | yes, `FAILED` |
| — | Same key, same body, original finished | **Replay**: original status + body, `Idempotent-Replayed: true`. Checked *before* rows 3–6, so a later change (receiver deactivated, KYC revoked) can't turn a done transfer into a 403 | already stored |
| — | Same key, different amount or receiver | `422 IDEMPOTENCY_KEY_REUSED` | no |
| Lock wait too long | `503 TRY_AGAIN` (safe to retry with the same key) | no |

Rule of thumb: input errors are not stored (retrying gives the same answer anyway). A
business decision (insufficient funds) is stored, so a retry with the same key returns the
same decision. To try again after topping up, the client uses a **new** key.

### `POST /api/me/topups`

Header: `Idempotency-Key` (required). Body `{ "amountPaise": 100000 }`. Caller must be `ACTIVE`
(KYC not required; assumption, `TODO(verify)` against RBI minimum-KYC rules).
At most ₹1,00,000 per top-up (`wallet.topup.max-amount-paise: 10000000`, D37); above that:
`422 TOPUP_LIMIT_EXCEEDED` with `"maxAmountPaise": 10000000`, no row stored, nothing charged.

Always answers `202 Accepted` with `Location: /api/me/topups/{id}` and the top-up's **current** state:

```json
{ "transactionId": 77, "status": "PENDING", "amountPaise": 100000,
  "failureReason": null, "createdAt": "…", "completedAt": null }
```

`refundStatus` (step 9): `null` (nothing owed), `PENDING` (we owe it and keep retrying), `DONE`, `MANUAL`
(retries gave up; support must act). Only ever set on a `FAILED` top-up the gateway had captured.

`status`: `PENDING` → `SUCCESS` | `FAILED`. `failureReason`: `DECLINED`, `TIMED_OUT` (the gateway never
received the charge), `GATEWAY_UNAVAILABLE`, `CREDIT_FAILED` (charged, could not credit, refunded).
A top-up can stay `PENDING` past 60s while the gateway itself says it is still processing (D38).
A retry with the same key gets the same `transactionId` with its status *now* (it may have moved
from `PENDING` to `SUCCESS`), plus `Idempotent-Replayed: true`, and never charges again (D32).
Same key with a different amount, or a transfer's key: `422 IDEMPOTENCY_KEY_REUSED`.

### `GET /api/me/topups/{id}`

Poll a top-up. Someone else's id, or a transfer's id: `404 TOPUP_NOT_FOUND` (not 403, so ids can't be probed).

### Errors (all endpoints)

Every error is `application/problem+json` (RFC 7807) with a stable `code`:

```json
{ "type": "about:blank", "title": "Unprocessable Entity", "status": 422,
  "detail": "…human text, written by us…", "instance": "/api/me/transfers",
  "code": "INSUFFICIENT_FUNDS", "transactionId": 42 }
```

Clients branch on `code`, never on `detail`. Exception messages are never copied into `detail`.
No stack traces, no exception class names, no echoed input values (D33).

| Status | `code` | When |
|---|---|---|
| 400 | `VALIDATION_FAILED` | Bean validation, or a field of the wrong JSON type (`amountPaise: 1.5` or `"100"`); `detail` names fields, never values |
| 400 | `MALFORMED_REQUEST` | Body missing or not JSON |
| 400 | `INVALID_PARAMETER` / `MISSING_PARAMETER` | Wrong type (`/topups/abc`), missing param/header |
| 400 | `INVALID_AMOUNT`, `INVALID_CURSOR`, `INVALID_LIMIT`, `SELF_TRANSFER`, `IDEMPOTENCY_KEY_REQUIRED` | Business input checks |
| 401 | `UNAUTHENTICATED` | No token (from the security filter, same JSON shape) |
| 401 | `INVALID_TOKEN` | Bad signature, expired, wrong issuer |
| 401 | `INVALID_CREDENTIALS` | Wrong phone/PIN |
| 403 | `ACCOUNT_INACTIVE`, `KYC_NOT_VERIFIED`, `RECEIVER_NOT_ALLOWED`, `FORBIDDEN` | Policy |
| 404 | `RECEIVER_NOT_FOUND`, `TOPUP_NOT_FOUND`, `NOT_FOUND` | Unknown receiver / resource / path |
| 405 | `METHOD_NOT_ALLOWED` | With `Allow` header |
| 409 | `REQUEST_IN_PROGRESS` | Replay of a row still `PENDING` (transfers: can't happen) |
| 415 | `UNSUPPORTED_MEDIA_TYPE` | Body not `application/json` |
| 422 | `INSUFFICIENT_FUNDS` (+`transactionId`), `IDEMPOTENCY_KEY_REUSED`, `TOPUP_LIMIT_EXCEEDED` (+`maxAmountPaise`) | Business decision / key reuse / limit |
| 429 | `TOO_MANY_ATTEMPTS` | PIN lockout, with `Retry-After` |
| 503 | `TRY_AGAIN` | Lock wait timed out, or deadlock retries ran out. Nothing moved. `Retry-After: 1` |
| 500 | `INTERNAL_ERROR` (+`errorId`) | A bug. Full stack trace in our log under the same `errorId` |

### `GET /api/me/history?limit=20&cursor=<opaque>`

Reads `ledger_entries` for my wallet. Money sent (negative entries) and received (positive)
are already in the same place, so no `OR`/`UNION` is needed. Newest first, with **keyset
pagination**: `WHERE wallet_id = :me AND id < :cursor ORDER BY id DESC LIMIT :limit + 1`.
`limit` defaults to 20 (max 100). Fetching one extra row tells us whether there is a next page.

```json
{ "items": [
    { "transactionId": 42, "type": "TRANSFER", "direction": "DEBIT", "amountPaise": 5000,
      "balanceAfterPaise": 145000, "counterpartyName": "Ravi K.",
      "createdAt": "2026-12-19T09:00:00Z" },
    { "transactionId": 1, "type": "SEED", "direction": "CREDIT", "amountPaise": 150000,
      "balanceAfterPaise": 150000, "counterpartyName": null,
      "createdAt": "2026-12-19T08:00:00Z" } ],
  "nextCursor": "djE6MTIz" }
```

- `amountPaise` is always positive; `direction` says which way the money went.
- **About the other person, only a short name** (`"Ravi K."`) is returned. No phone (not even
  masked), email, PAN, user id or wallet id. The query does not even `SELECT` the phone (D21).
- `nextCursor` is opaque (base64url of `v1:<last entry id>`) and `null` on the last page. A
  forged cursor can only move within your own history, because the query always filters by
  your wallet.
- Errors: `400 INVALID_CURSOR`, `400 INVALID_LIMIT`, `401` with no token, `403 ACCOUNT_INACTIVE`.

**Query plan** (checked by `HistoryQueryPlanTest`; it loads 50,000 entries across 200 wallets,
runs ANALYZE, then `EXPLAIN (ANALYZE, BUFFERS)` on the app's exact SQL). Expected shape:

```
Limit
  -> Nested Loop Left Join                    (users, by primary key)
       -> Nested Loop Left Join               (wallets, by primary key)
            -> Nested Loop                    (transactions, by primary key)
                 -> Index Scan using ix_ledger_wallet_id on ledger_entries le
                      Index Cond: ((wallet_id = …) AND (id < …))
```

The test checks only what matters: an index scan on `ix_ledger_wallet_id` with both conditions
inside the index, no `Sort` node, and no `Seq Scan on ledger_entries`. The join nodes above it
may come out in a different order or type. The real plan is printed in the test output.

`nextCursor` is `null` on the last page. Failed transfers are not in history (no money
moved). The transfer response (and its replay) carries the outcome; a generic
`GET /api/me/transactions/{id}` was planned but not built.

---

## 4. The transfer flow

> **Status (step 4):** all of this is live except step 7 (notification). The original no-lock
> version is kept as a test-only copy (`NaiveTransfer`) so `NaiveTransferProofTest` keeps
> proving the bug.

```
POST /api/me/transfers  (user from token, Idempotency-Key header)
 0. Bean validation: amount > 0, phone format. Key header present and well-formed.
 ── BEGIN DB transaction ── SET LOCAL lock_timeout ──────────────────────
 1. SELECT the row for (me, key)?  found → hash differs ? 422 KEY_REUSED : REPLAY it.
 2. Receiver exists? not me? I'm ACTIVE + KYC VERIFIED? receiver ACTIVE?
      any failure → 4xx, roll back, nothing stored (the key is NOT used up)
 3. Claim the key:
      INSERT … status='PENDING' … ON CONFLICT (initiated_by, idempotency_key) DO NOTHING RETURNING id
      no row returned → an identical request committed first → load it → REPLAY (or 422)
 4. Lock wallets: lockById(min id), then lockById(max id)
 5. balance < amount → mark row FAILED (INSUFFICIENT_FUNDS) → COMMIT → 422
 6. debit, credit, INSERT two ledger_entries, mark row SUCCESS
 ── COMMIT: key + money + ledger become visible together, or not at all ──
 7. (later) after commit: notify both users
```

The `PENDING` in step 3 never becomes visible to anyone else: it is inside the same DB
transaction and is replaced by `SUCCESS`/`FAILED` before commit. If the process dies
mid-way, the whole DB transaction rolls back — no row, no money moved, and the client's
retry with the same key starts fresh.

**Why step 3 is `ON CONFLICT DO NOTHING` and not "SELECT, then INSERT":** two retries
arriving at the same moment would both see "key not used" and both insert. With the unique
constraint, Postgres makes the second `INSERT` wait until the first commits, then does
nothing — so the second request loads the first one's result. (A plain `INSERT` would
throw, and in Postgres a failed statement aborts the whole DB transaction.)

**Why step 4 locks in id order:** if A→B locks A then B while B→A locks B then A, each
holds the lock the other needs — a deadlock. Locking the lower id first means both requests
queue for the same first lock.

**Lock wait limit:** each transfer sets `SET LOCAL lock_timeout` (`wallet.transfer.lock-timeout`,
starting value `2s`, a guess to tune, not a measured number). On timeout: `503 TRY_AGAIN` +
`Retry-After: 1`, the transaction rolls back and nothing is stored. With virtual threads, thousands of requests
can wait on one hot wallet; without a timeout they would also hold every pooled DB
connection while waiting.

---

### Top-up flow (steps 6 and 8)

```
POST /topups ─ amount > ₹1 lakh? → 422 (nothing stored)
             ─ tx1: claim key, INSERT PENDING ─ COMMIT ─ gateway.charge() ─▶ 202 PENDING
                                                         └ unreachable → CAS → FAILED GATEWAY_UNAVAILABLE
later, exactly one of these wins (every arrow is the CAS  UPDATE … WHERE id=? AND status='PENDING'):
  callback CAPTURED ─ tx2: CAS → SUCCESS, lock wallet, credit, ledger ─ COMMIT
  callback DECLINED ─ tx2: CAS → FAILED DECLINED
  reconcile (every 10s, PENDING top-ups older than 60s):
     phase 1  short tx: SELECT ids … FOR UPDATE SKIP LOCKED, COMMIT   (skips rows a callback is finishing)
     phase 2  per id, no tx open: gateway.status(id), then
              CAPTURED    → same path as callback CAPTURED → SUCCESS
              DECLINED    → same path as callback DECLINED → FAILED DECLINED
              NOT_FOUND   → CAS → FAILED TIMED_OUT            (no money was taken)
              PROCESSING  → stay PENDING, log warning, ask again next round
              unreachable → stay PENDING, stop this round
              CAPTURED, credit fails non-transiently → CAS → FAILED CREDIT_FAILED + refund owed
losers: CAPTURED after FAILED → no credit, refund owed        duplicate callback → no-op

"refund owed" (step 9) = refund_status PENDING written in the SAME transaction as FAILED; then
  after commit: RefundService.attemptNow ─ claim (lease) ─ gateway.refund() ─ DONE
                                                       └ fails / app crashes → still PENDING on disk
  every 10s:    retryDueOnce ─ claim due rows (SKIP LOCKED) ─ gateway.refund() ─ DONE | backoff | MANUAL
```

**Why the race is safe.** Callback vs reconcile on the same row at the same instant:

| Who changes the row first | What the other one does | Result |
|---|---|---|
| Callback is mid-commit when reconcile picks candidates | Phase 1's `FOR UPDATE SKIP LOCKED` skips the row; next round it isn't `PENDING` | `SUCCESS`, credited |
| Callback commits between reconcile's phase 1 and its CAS | Reconcile's CAS updates 0 rows → `ALREADY_FINISHED`, does nothing | Callback's result |
| Reconcile (gateway said CAPTURED) | Callback's CAS waits, then re-checks `status = 'PENDING'` → false → 0 rows → `ALREADY_FINISHED` | `SUCCESS`, credited once |
| Reconcile (gateway said NOT_FOUND, then a charge lands anyway) | Callback's CAS waits; after reconcile commits it sees `FAILED` → no credit, refund | `FAILED TIMED_OUT`, refund requested, never credited |

Without the `AND status = 'PENDING'`: callback reads PENDING at 59.9s, sweeper reads PENDING at 60.0s,
callback credits and writes SUCCESS, sweeper writes FAILED over it. The wallet has the money, the
transaction says FAILED, the user sees "failed", and a reconciliation job would refund money the user already has.

## 5. Runtime notes

- `spring.threads.virtual.enabled=true` — each request runs on a virtual thread. JDBC is
  blocking, which is fine on virtual threads. The **real** concurrency limit is the Hikari
  connection pool size, not the thread count.
- `spring.jpa.open-in-view=false` — otherwise a DB connection is held for the whole HTTP
  request, including JSON serialization.
- Java 21 virtual threads get "pinned" to their carrier thread while inside a
  `synchronized` block that blocks. Avoid `synchronized` around I/O in our code; use
  `ReentrantLock` if a lock is ever needed. (JDK 24 removed most pinning — JEP 491 — but we
  are on 21.)
- Logging never contains a PIN, PAN or token (D34): no request-detail logging, no SQL or bind-parameter
  logging, Postgres `logServerErrorDetail=false` (drops "Failing row contains (…)"), and a logback
  pattern that replaces anything shaped like a JWT or PAN with `[REDACTED]` as a backstop.
- Async work (`@Async`) and the scheduler run on virtual threads (`spring.threads.virtual.enabled`).
- Secrets (`WALLET_DB_URL`, `WALLET_DB_USERNAME`, `WALLET_DB_PASSWORD`, `WALLET_JWT_SECRET`,
  `WALLET_SEED_PIN`) come from environment variables only. The app refuses to start if
  `WALLET_JWT_SECRET` is missing or shorter than 32 bytes.
- Seed data: a repeatable Flyway migration (`db/seed/R__seed_dev_users.sql`), loaded only in
  the `dev` and `test` profiles. PINs are bcrypt-hashed in SQL with `pgcrypto` from the
  `WALLET_SEED_PIN` placeholder; the script refuses to run unless it is exactly 6 digits. Seeded users:
  Asha (verified, ₹10,000), Ravi (verified, ₹5,000), Meera (**KYC pending**, ₹1,000),
  Kabir (**inactive**, ₹2,000).

---

## 6. Build plan

Each step ends with: tests green, code walkthrough, "what the original got wrong here",
DESIGN.md updated, three interview questions.

| Step | What | Key tests |
|---|---|---|
| 0 | Project skeleton, Flyway V1 schema, Testcontainers base test | Context loads; migration applies; constraints reject negative balance |
| 1+2 | Entities + login (phone + PIN, JWT, lockout) + `GET /api/me/wallet` (done together: login needs the User entity) | 401 without or with a forged/expired token; A can't read B; inactive can't log in; KYC-pending can view; 20 parallel wrong PINs → exactly 5 checked |
| 3 | Transfers with ordered locking | 50 parallel ₹10 sends from ₹100 → exactly 10 succeed, balance 0; A→B and B→A in parallel never deadlock; money is conserved |
| 4 | Idempotency on transfers | Same key ×20 in parallel → one transaction; same key + different amount → 422 |
| 5 | Top-ups (instant) | Idempotent; ledger entry written |
| 6 | History with keyset pagination | Pages don't skip or repeat while new entries arrive |
| 7 | Notifications after commit | No notification when the transfer rolls back |
| 8 | Top-up via simulated gateway: `PENDING` + 1-minute timeout | Sweeper fails stale `PENDING`; late callback after timeout cannot credit |

Actual order: history was done as 3a; notifications + errors became step 5; top-up (straight to
the gateway version; the instant version was skipped) + timeout + retry became step 6.

---

## 7. Decisions log

| # | Decision | Picked | Alternatives | Why |
|---|---|---|---|---|
| D1 | Money type | `long` paise / `BIGINT` | `BigDecimal` / `DECIMAL(19,2)`; `double` | The requirement says whole minor units. Integers can't produce ₹0.005 or rounding drift. `double` is never OK for money. `long` holds ~9.2×10¹⁶ paise — far beyond any wallet. |
| D2 | Concurrent transfers | **Pessimistic lock**: `SELECT … FOR UPDATE` on both wallet rows, lowest id first, plus `lock_timeout` | (a) **Optimistic**: `@Version` column, `UPDATE … WHERE version = ?`, retry on conflict. (b) **Conditional UPDATE**: `UPDATE wallets SET balance = balance - :amt WHERE id = :id AND balance >= :amt`, 0 rows = insufficient. (c) `SERIALIZABLE`. (d) Redis lock | See the comparison below. In short: NFR 3 is *many sends from the same wallet at once*, which is high contention. A lock queues them; optimistic makes them fight and retry. Conditional UPDATE is the best single-row tool, but a transfer touches two rows and needs the same lock ordering anyway, plus awkward undo logic. |
| D3 | Record of money movement | `transactions` (requests) + `ledger_entries` (signed movements) | Single `transactions` table with sender/receiver (original); balance computed only from a SUM | One table can't express top-ups cleanly (no sender) and can't be reconciled. Ledger + cached balance gives fast reads **and** an audit: `SUM(entries) == balance`. |
| D4 | Idempotency storage | Columns on `transactions`: `UNIQUE (initiated_by, idempotency_key)` + `request_hash`; claimed with `INSERT … ON CONFLICT DO NOTHING` in the same DB transaction as the money | Separate `idempotency_keys` table storing the raw HTTP response; Redis `SET NX` with TTL; "SELECT, then INSERT" | Key, money and ledger commit together, so there's no state where the key is saved but money didn't move, or the reverse. Redis isn't in the DB transaction and can evict keys. "SELECT then INSERT" lets two identical requests both see "unused". A separate table is the right move once many endpoints need idempotency. |
| D25 | When to check the key | Look up (user, key) **before** business validation, replay from stored rows | Validate first, then check the key | A retry must describe what already happened. If the receiver was deactivated after a successful transfer, validate-first would answer 403, and the client would think the money didn't move. |
| D26 | Replay response | Same status code and same body, rebuilt from stored rows, plus `Idempotent-Replayed: true` | `200` for replays; cache the raw response bytes | The client code path stays identical for first try and retry. Rebuilding from rows avoids storing response blobs; the test checks the bodies are byte-for-byte equal. Cost: the response may only contain fields we can rebuild from stored rows. |
| D27 | Which failures use up a key | Only decisions made after claiming the key (insufficient funds is stored `FAILED` and replayed). Input or validation errors (404, 403, 400) store nothing | Store every outcome | An unknown phone or missing KYC isn't "the transfer happened". The user fixes the typo and retries with the same key. Insufficient funds is a real decision about *this* request, so a retry gets the same answer; a new attempt needs a new key. Keys never expire (they are per user); add a cleanup job if the table grows. |
| D5 | Transfer status lifecycle | Synchronous and atomic: only `SUCCESS` / `FAILED` are ever visible | `PENDING` row + async worker + 1-minute timeout (original NFR 2) | Both wallets are in one database, so one DB transaction already guarantees "all or nothing". A visible `PENDING` plus a timer adds a crash window where money is debited but the row is marked `FAILED`. The timeout rule is kept where it is real: top-ups through an external gateway (step 8). |
| D6 | Authentication | Phone + 6-digit PIN → HS256 JWT via Spring Security's OAuth2 resource server | HTTP Basic; server-side sessions; phone OTP; device binding | Simulates "phone inbuilt" auth: the real thing binds a key to the device, and the server still verifies a credential and issues a token. Stateless and the standard Spring way. Weakness: a 6-digit PIN has only 10⁶ values, so a leaked bcrypt hash can be brute-forced offline. Production would add device binding or a server-side pepper (an HMAC key kept outside the DB). |
| D7 | Whose wallet? | Always from the token; `/api/me/...` paths | `{userId}` in path (original) + check it equals the token user | With `/me` there is nothing to forget to check. |
| D8 | Identify the receiver | Phone number | Internal user id / wallet id | How real wallets work; doesn't expose internal ids. |
| D9 | History pagination | Keyset (cursor) on `ledger_entries.id`, index `(wallet_id, id DESC)` | `OFFSET`/`LIMIT`; keyset on `(created_at, id)` | **Offset shifts:** you load page 1 (items 1–5), a new transfer arrives, you ask for `OFFSET 5`. Everything has moved down one place, so page 2 starts with the old item 5 again (a duplicate). **Offset gets slower:** `OFFSET 10000` makes Postgres read and throw away 10,000 rows. A cursor means "entries below id X", which doesn't move and costs the same on page 1 or page 500. Ordering by `id` alone is enough: once transfers lock the wallet row (step 3), one wallet's entries get ids in commit order. `created_at` can tie, and `id` can't. Trade-off: no "jump to page 7", only next page. |
| D21 | Counterparty data in history | Short display name only (`Ravi K.`) | Full name; masked phone (`******0002`); phone | Data minimisation: show only what's needed to recognise the person. Even a masked phone leaks digits and links accounts across apps. The query never selects the phone, so a future change to the JSON can't leak it by accident. PAN isn't stored at all (D11). |
| D22 | History query style | Plain SQL with `JdbcClient` | JPA entities + JPQL; Spring Data projections | It's a joined, paged, read-only view. SQL makes the index use and the selected columns obvious, and lets the plan test `EXPLAIN` the exact text. |
| D23 | Proving a race in a test | A test-only hook (`TransferTestHook`) holds two transfers between "checked" and "written" with a `CyclicBarrier`. Plus timing-based tests with 50 parallel requests | Only timing-based tests; `Thread.sleep` in production code; skip testing races | Timing-based race tests pass on some runs and fail on others. The barrier forces the bad interleaving on every run, so the bug and later the fix can be proven. There is no production bean; it costs one no-op call. |
| D24 | Transfer validation order | amount → idempotency key → receiver exists → not self → sender active + KYC → receiver active | Sender KYC check first | Your order. Known side effect: a KYC-pending user who can't send can still learn whether a phone is registered (404 vs 403). Low impact, because a wallet shows the receiver's name before you pay anyway. Worth revisiting if that matters. |
| D10 | Notifications | Event published inside the transfer transaction; `@TransactionalEventListener(AFTER_COMMIT)` + `@Async` (virtual thread); each recipient in its own try/catch; logged only (no real push) | Send inside the DB transaction (original order); synchronous after commit; transactional outbox; CDC → Kafka | Never notify about money that might roll back. Never hold row locks or a pooled connection while calling something slow. A push failure can't affect money that is already committed. **Guarantee: at-most-once.** A crash right after commit loses the notification silently (see "Crash after commit" below). Outbox deliberately not built (your call); it's the upgrade path. |
| D11 | PII | Drop PAN and address | Store encrypted | No feature uses them. Data you don't store can't leak. |
| D12 | IDs | `BIGINT` identity | UUID | Simple and index-friendly. Ids being guessable doesn't matter because every read checks ownership. |
| D13 | Web stack | Spring MVC + virtual threads | WebFlux | JPA/JDBC block anyway; virtual threads give cheap concurrency with plain, debuggable code. |
| D14 | Account eligibility | Login: `ACTIVE` only. View: `ACTIVE`, any KYC. Send: `ACTIVE` + `VERIFIED`. Receive: `ACTIVE` | No checks (original) | Confirmed by you in step 1+2. The original listed KYC/status fields but never used them. Rules live in one class (`AccountPolicy`). |
| D18 | PIN brute-force protection | Count the attempt atomically *before* checking the PIN (one conditional `UPDATE`), lock after 5, reset on success | Check the PIN, then increment in Java; rate limit by IP; captcha | Check-then-increment is a read-modify-write race: 20 parallel guesses all read "0 failures" and all get checked. Counting first means Postgres hands out exactly 5 slots. IP limits are worth adding later but don't stop a botnet. Trade-off: an attacker can lock a victim out (denial of service) by guessing wrong 5 times. |
| D19 | Where permissions live | Token = identity only. Status/KYC read from the DB on each request | Put `status`/`kyc` (or scopes like `wallet:send`) in the JWT | Claims go stale: a user deactivated a minute after login would keep access for the whole token lifetime. One primary-key lookup per request is cheap, and every wallet call hits the DB anyway. |
| D20 | Login implementation | Plain `AuthService` (find user, reserve attempt, bcrypt check, issue token); not `` | Spring's `AuthenticationManager` + `DaoAuthenticationProvider` + `UserDetailsService` | Fewer moving parts to explain, and lockout and error codes are easy to control. Not ``, so no pooled DB connection is held while bcrypt runs. |
| D15 | Seed data | Repeatable Flyway SQL (`R__`), dev/test profiles only, bcrypt via `pgcrypto` | Java startup runner (first plan); versioned `V__` seed; hardcoded bcrypt hash in SQL | Keeps step 0 pure SQL, no entities or Security dependency needed yet. `R__` runs after all versioned migrations, so new `V2`, `V3` never end up "older" than the seed. A hardcoded hash is a committed credential. Cost: Flyway placeholder plus Postgres dollar-quoting is less obvious than Java. |
| D16 | Local DB | `docker-compose.yml` for manual runs; Testcontainers for tests (and `spring-boot:test-run`) | Only Testcontainers; `spring-boot-docker-compose` dependency | Compose is handy for poking at the DB with psql between runs. Tests never depend on it, so they work on a clean machine. No extra dependency needed for either. |
| D17 | Rules in the DB | Named `CHECK`/`UNIQUE` constraints for every money rule | Validate only in Java | Java has bugs; the DB is the last line of defense. Named constraints let the app map a violation to a clear error code later. |

| D28 | "Fail if not done in 1 minute" | A sweeper every 10s fails rows `PENDING` for over 60s (`TIMED_OUT`). Selects with `FOR UPDATE SKIP LOCKED`, batch of 500, then CAS-updates. Cutoff from the app `Clock`, matching how `created_at` is written | A per-transaction timer (`ScheduledExecutor` per row); DB-side `pg_cron`; asking the gateway for the status before failing | A per-row timer lives in memory and dies with the process; the sweeper re-derives everything from the DB, so it survives restarts. `SKIP LOCKED` means it never waits for a callback in progress and several instances can run at once. In practice only top-ups qualify: transfer `PENDING` rows are never committed (D5). **Superseded in step 8 by D38:** stale rows are reconciled against `gateway.status` instead of failed blindly. Known gap: app clocks across instances can drift; the 10s interval and 60s timeout are starting values, not measured. |
| D29 | How a status changes | Compare-and-set: `UPDATE … SET status = ? WHERE id = ? AND status = 'PENDING'`, check rows = 1 | Load entity, check status in Java, save (`markSucceeded`); `@Version` column; `SELECT … FOR UPDATE` then check | Load-check-save is the same read-modify-write race as the original balance bug. The CAS is one atomic statement, and Postgres re-checks the `WHERE` after waiting for a concurrent writer, so exactly one actor leaves `PENDING`. `@Version` would also work but needs a retry loop for no gain. Transfers keep `markSucceeded` because their `PENDING` row is never visible to anyone else. |
| D30 | What to retry | `TransientRetry`: only SQLSTATE `40P01` (deadlock) and `40001` (serialization), max 3 attempts, backoff × attempt + jitter, wrapped **outside** the transaction | Spring Retry / Resilience4j (new dependency); retry every `ConcurrencyFailureException`; no retry | Business outcomes never change on retry (insufficient funds is a normal `FAILED` result, not even an exception), and retrying a money decision is how double-spends start. Lock timeout `55P03` is deliberately excluded: we already waited; the client gets 503. Spring maps deadlock and lock timeout to the same exception class, so we must look at the SQLSTATE. Retrying inside the transaction can't work: Postgres has aborted it. With ordered locks we don't expect deadlocks at all, so this is defence in depth. `40001` only happens under `SERIALIZABLE`, which we don't use. |
| D31 | Gateway callback | In-process interface (`GatewayCallbacks`), called from the fake gateway's virtual thread. Verifies the amount; duplicates are no-ops; `CAPTURED` after `FAILED` → refund, never credit | HTTP webhook endpoint now; credit late captures | An HTTP webhook needs a shared signing secret (HMAC over the body, from env), a `permitAll` path and replay protection: real work, but not what this step is about. The handler logic is identical either way. Crediting a late capture would contradict what the user was already told ("failed") and could double-credit if they topped up again. |
| D32 | Top-up start | Commit the `PENDING` row (tx1), **then** call the gateway outside any transaction; `202` + `Location`; a replay shows the current status | Call the gateway first, then insert; call it inside the transaction; replay the original `202 PENDING` body | Crash between commit and charge leaves a `PENDING` row nobody paid for, and the sweeper cleans it up: safe. Charging first and crashing leaves money taken with no record: unsafe. Inside the transaction, a slow gateway holds a DB connection, and a rollback can't un-charge a card. Replaying a stale `PENDING` would make the client poll needlessly, so a top-up replay deliberately differs from D26. "Unreachable" (connection refused) is definite, so we fail immediately; a **timeout** is ambiguous (they may have charged) and must stay `PENDING`. |
| D33 | Error format | One `ProblemDetail` shape everywhere, including Spring MVC's own errors (subclassing `ResponseEntityExceptionHandler`) and Spring Security 401/403 (custom entry point and access-denied handler) | Spring defaults (three different shapes, empty 401 body); a custom error DTO | Clients parse one shape. `code` is the contract; `detail` is ours, never an exception message (which can contain SQL or input). Bugs return `500 INTERNAL_ERROR` with an `errorId` that matches the server log line. `server.error.include-*` set to never for the fallback `/error` page. |
| D34 | Secrets in logs | Layers: (1) code never logs bodies, PINs or tokens (`LoginRequest.toString` masks, validation errors omit values); (2) config turns off request-detail, SQL and bind logging, and Postgres error detail; (3) logback replaces JWT- and PAN-shaped text with `[REDACTED]`; (4) a test drives risky paths and greps the output | A masking library; only (1) | Each layer catches a different mistake. A 6-digit PIN can't be pattern-masked (it looks like any number), so for PINs only (1), (2) and (4) work. |
| D35 | SQL error translation | Explicit `JdbcTemplate` bean with `SQLErrorCodeSQLExceptionTranslator` (Spring's Postgres SQLSTATE table) | Spring 6 default (`SQLExceptionSubclassTranslator`); map SQLSTATEs in the exception handler | Found in step 7: the default doesn't know `55P03`, so a lock timeout inside `JdbcTemplate` (the idempotency-key claim, the top-up CAS) became a 500 while the same error via JPA became 503. One translator for both paths. |
| D37 | Top-up maximum | ₹1,00,000 per top-up (10,000,000 paise), in config `wallet.topup.max-amount-paise`; checked before the key is claimed; `422 TOPUP_LIMIT_EXCEEDED` + `maxAmountPaise` | `@Max` on the DTO (→ generic `VALIDATION_FAILED`); a DB `CHECK`; no cap | Limit set by the product owner in step 8. A stable code lets the app show "max ₹1 lakh" without parsing text. Checking before the claim means an over-limit request leaves no row and never reaches the gateway. Not in the DB: the number is policy and would need a migration to change. Not built: daily/monthly top-up totals and a wallet balance cap (real wallet rules have both; values `TODO(verify)`). With the cap, the step-7 overflow needs about 9×10¹¹ max top-ups into one wallet. |
| D38 | No callback within 60s | Reconcile: ask `gateway.status(id)` and act on the gateway's answer through the same CAS paths; fail as `TIMED_OUT` only on `NOT_FOUND`; `PROCESSING`/unreachable stay `PENDING`; a capture we can't credit is failed `CREDIT_FAILED` and refunded | Blind `TIMED_OUT` (step 6); refund every stale capture; a separate nightly job over the gateway's settlement file | "No callback" ≠ "no money": a lost webhook or a crashed credit left the user charged and told "failed" (step 7). The gateway owns the truth, so ask it. Never fail a row while a capture could still land with no one to refund it. `CREDIT_FAILED` closes the loop for bugs: the crashed credit rolled back, so the row is still `PENDING` and exactly one CAS (credit or fail) can win. Transient DB errors (`TransientDataAccessException`, `RecoverableDataAccessException`, `DataAccessResourceFailureException`) keep it `PENDING` instead of refunding. Gateway call is outside any transaction; the candidate select's `SKIP LOCKED` is kept so a row a callback is finishing isn't touched. Not built: an alert threshold for rows stuck in `PROCESSING` (now a warning every round), and the daily settlement-file reconciliation that also catches captures we have **no** row for. |
| D39 | Refund delivery | Refund **requested** in the transaction that fails the top-up (`refund_status = PENDING`, CAS on `refund_status IS NULL`); after commit a fast-path attempt; a retrier every 10s claims due rows with a lease (`refund_attempts + 1`, `refund_next_attempt_at = now + 30s`, `SKIP LOCKED`), calls `gateway.refund`, then `DONE`, or backoff (5s × 2ⁿ⁻¹, max 10m), or `MANUAL` after 10 attempts. Gateway refund is idempotent by our transaction id | Call `refund()` after commit and hope (steps 6 and 8); a separate `refunds`/outbox table; Spring `@Retryable`/Resilience4j (new dependency); retry forever | Writing the debt in the same transaction as `FAILED` means no crash can leave "told failed, no refund owed". The claim is one `UPDATE … RETURNING`, so two workers can't take the same row while the lease holds; if a lease expires mid-call, the gateway's idempotency makes the second call a no-op (at-least-once + idempotent receiver). Columns, not a table: a refund is 1:1 with a top-up and always the full amount; a table is the upgrade if partial or multiple refunds appear. The failure write checks `refund_attempts = <ours>` so a stale worker can't shorten a newer lease. `MANUAL` instead of forever: a refund failing 10 times is a support case, not a timing problem. Also fixes a step-6 bug: every duplicate late callback used to call `refund()` again. All numbers are starting values, not tuned. |
| D40 | Manual test console | One static `index.html` (plain JS + `fetch`, no build step, no dependency) served by Spring Boot; Spring Security opens only `GET /` and `GET /index.html`; token kept in a JS variable | A separate SPA project; Swagger UI (new dependency); `permitAll` on all static resources; token in `localStorage` | The page is public but holds no data: every API call still needs a token, and opening only two exact paths means a stray static file can't become public by accident. A token in `localStorage` can be read by any script that ever runs on the origin (XSS); in memory, it dies with the tab. Server text is rendered with `textContent` only, never `innerHTML`. Amounts are sent exactly as typed, so the server's validation is what you see. Served in every profile; in a real product it would be dev-only or removed. |
| D36 | JSON numbers for money | `accept-float-as-int: false`, `allow-coercion-of-scalars: false`; wrong type → `400 VALIDATION_FAILED` naming the field | Jackson defaults; custom deserializer | Found in step 7: `1.5` silently moved 1 paise; `"100"` and `1e3` were accepted. A money API must reject anything that isn't a JSON integer. Accepted leniency: a JSON number for `toPhone` is still accepted as a string (the `@Pattern` check still applies). |

#### Crash after commit: what is lost (notifications, D10)

The `TransferCompleted` event exists only in JVM memory: first in the transaction's
after-commit callback list, then as a task for a virtual thread. If the process dies after
Postgres says `COMMIT OK` and before `notifier.send` returns (kill -9, OOM kill, a node lost, a deploy that doesn't drain):

- **Lost:** one or both push notifications for a transfer that really happened. It can be partial: the sender is told, the receiver isn't.
- **Not lost:** the money. Transaction, balances and ledger are committed. The history API shows it.
- **Why nobody notices:** nothing durable says "notification owed", so nothing can retry or even alert. The miss is silent.
- **Graceful shutdown:** may also drop queued tasks unless the executor waits for them. `TODO(verify)`: I haven't checked whether Boot's virtual-thread `applicationTaskExecutor` waits on shutdown by default.
- **Guarantee today:** at-most-once. Fine for a "you received ₹X" nicety; not fine for anything legally required (e.g. a debit alert, if regulation requires one).

How you would fix it (talk only, not built):
- **Transactional outbox:** insert a `notifications_outbox` row in the same transaction as the money. A poller or relay sends it and marks it sent. That makes delivery at-least-once, so duplicates are possible: dedupe on `(transaction_id, user_id)` or a push collapse key. This is the "dual write" problem: you can't atomically write to the DB *and* call another system, so you write intent to the DB and deliver from there.
- **CDC:** Debezium reads the Postgres WAL for `transactions` rows becoming `SUCCESS` and publishes them to Kafka. Nothing extra to write in the app, but more infrastructure.
- **Contrast with top-ups:** the top-up `PENDING` row *is* durable intent. A crash between commit and `gateway.charge` is recovered by the sweeper. That is the outbox idea already at work.

#### D2 in detail: three ways to stop the race

Scenario for all three: 50 requests send ₹10 each from a ₹100 wallet at the same moment.

| | Pessimistic (`FOR UPDATE`) | Optimistic (`@Version`) | Conditional `UPDATE` |
|---|---|---|---|
| How it stops the race | 2nd request **waits** at the lock, then reads the fresh balance | 2nd request's `UPDATE … WHERE version = 7` matches 0 rows, so it throws and retries | The check is *inside* the write: `WHERE balance >= 1000`. No separate read |
| 50 requests on one wallet | They queue; each runs once. 10 succeed, 40 get insufficient funds | Round 1: 1 wins, 49 retry. Round 2: 1 wins, 48 retry… about 50+49+…+1 ≈ 1,275 attempts in the worst case. Needs a retry loop with a cap, and users see failures when retries run out | Each `UPDATE` waits for the row anyway (row lock until commit). 10 succeed. Efficient |
| A→B and B→A | Deadlock **unless** locks are taken in a fixed order (we sort by id) | No row locks held while reading, so no deadlock in the read phase. The `UPDATE`s still lock rows until commit, so order still matters | Same as pessimistic: the two `UPDATE`s hold row locks until commit. Must run them in id order |
| Two rows (debit + credit) | Lock both, check, write both. Simple | Version check on both rows | If the credit runs first (lower id) and then the debit finds 0 rows, you must roll back the credit, which complicates "commit the FAILED row" |
| Balance for the ledger entry | Read under the lock, so exact | Exact (from the version you won with) | `RETURNING balance_paise` gives it |
| Good fit | Hot rows, money, short transactions | Rarely contended data (profile edits, settings) | Single-row counters (stock, quotas, one-sided debits) |

**Picked: pessimistic, lowest id first.** It is correct under exactly the contention the
requirements describe, has no retry logic, and is the easiest to explain and test. The costs
are that every transfer from one wallet runs one at a time (unavoidable for one balance), and
that a lock is held for the whole DB transaction, so the transaction must stay short: no HTTP
calls or notifications inside it (step 9 runs after commit). The DB `CHECK (balance >= 0)`
stays as a backstop.

### Open questions (defaults used until answered)

- Per-transfer / daily limits? Default: none. `TODO(verify)`
- ~~Top-up maximum~~ Answered in step 8: ₹1,00,000 per top-up (D37). Still open: daily/monthly top-up
  totals and a wallet balance cap. Default: none. `TODO(verify)`
- ~~Refunds are at-most-once~~ Built in step 9 (D39). Still open: who gets alerted on `MANUAL` refunds, and
  what does the user see meanwhile? Default: an error log line; the API shows `refundStatus: MANUAL`. `TODO(verify)`
- ~~Reconcile before timing out?~~ Built in step 8 (D38). Still open: when should a top-up stuck in
  `PROCESSING` page a human? Default: a warning log every sweep, no page. `TODO(verify)`

---

## Changes from the original

| Original | Problem | Fixed in |
|---|---|---|
| `Balance (decimal)` | Contradicts "whole minor units" in the same notes | D1 |
| Read balance, compare, then update | Two parallel sends both pass the check → overdraft / lost update | D2, §4 |
| Lock order not defined | A→B and B→A at once deadlock | §4 |
| One `Transactions` table | Top-ups have no sender; no audit trail | D3 |
| Idempotency key, no rules | Parallel retries, key reused with a different amount, what gets replayed | D4, §3 |
| "Mark failed after 1 min" for transfers | Unneeded for one DB; dangerous if money moved before the timer fires | D5 |
| "Mark failed after 1 min", no mechanism or race rule | Timer and a finishing callback both read `PENDING`; both write: credited but marked `FAILED` | D28, D29, §4 top-up flow |
| "Mark failed after 1 min" taken literally | A payment captured after its webhook was lost is marked `FAILED`; the user is charged and told "failed", nobody refunds | D38 |
| No refund concept at all | A late capture is either credited after "failed" or silently kept; a lost refund call is never noticed | D39 |
| No top-up limit | `Long.MAX_VALUE` top-up captured, credit overflowed, stranded | D37 |
| "Retries", no rule for what to retry | Retrying insufficient funds is pointless; retrying a charge without a key double-charges | D30 |
| "With error handling", no error model | Each failure has its own shape; stack traces and input echoed back | D33 |
| `{userid}` in URLs | Any logged-in user can read/move anyone's money (IDOR) | D7 |
| "Phone inbuilt" auth, no server-side credential | Server can't tell who's calling; nothing to stop PIN guessing | D6, D18 |
| KYC/status fields never checked | Inactive or un-KYC'd users could log in and send | D14, `AccountPolicy` |
| Push notification before receiver check / inside the transfer | Notifies for transfers that fail or roll back; holds locks while calling out | D10 |
| No amount validation | Negative amount reverses the transfer | §3 table |
| No self-transfer check | A→A "succeeds", writes a pointless ledger pair and pads history (and any per-transaction reward) | §3 table |
| No `UNIQUE(user_id)` on wallet | "One wallet per user" not enforced | §2 |
| No top-up API | Feature F4 missing from API list | §3 |
| History unpaginated, one direction | Huge responses; misses money received | D9 |
| PAN in plain text | PII liability | D11 |
| `Time` without timezone | Mixed-zone servers disagree on ordering | `TIMESTAMPTZ` |

---

## Step log

_Each step appends: what was built, what the original got wrong for that part, and any design change._

### Step 0 — skeleton, schema, seed (2026-12-19)

**Built:** Maven wrapper (Maven 3.9.16, checksum pinned), Spring Boot 3.5.16 parent, `V1__create_schema.sql` (4 tables, 23 named constraints: 17 CHECK/UNIQUE + 6 foreign keys, plus the history index), `R__seed_dev_users.sql` (4 users), `docker-compose.yml`, Testcontainers config, 12 tests (9 constraint tests, 3 seed tests).

**Tests:** NOT RUN. This machine has no Java runtime and no Docker. Run `./mvnw test` once both are installed.

**Original got wrong here:** `Balance (decimal)` (now `BIGINT` paise); no DB-level rules at all (now negative balance, amount ≤ 0, second wallet, reused key, self-transfer and zero ledger entry are all rejected by Postgres); no one-wallet-per-user constraint; plain-text PAN (dropped); `Time` with no timezone (now `TIMESTAMPTZ`).

**Design changes:** user status `BLOCKED` renamed `INACTIVE` (matches the seed spec); seeding moved from a Java runner to Flyway (D15); docker-compose added (D16); extra constraints (D17).

**Dependencies vs. the approved list:** `spring-boot-starter-validation`, `-security`, `-oauth2-resource-server` and `spring-security-test` are not added yet. They come in with the steps that use them. `org.testcontainers:junit-jupiter` is dropped: `@ServiceConnection` beans don't need it.

### Step 1+2 — entities, login, `GET /api/me/wallet` (2026-12-19)

Done as one step because login needs the `User` entity.

**Built:**
- `V2__pin_login.sql`: renames `password_hash` to `pin_hash`, adds `failed_pin_attempts` and `locked_until`. V1 is left untouched.
- Seed switched to `WALLET_SEED_PIN`.
- Entities `User` and `Wallet`.
- `AuthService`: phone + PIN, lockout via an atomic "reserve attempt" `UPDATE`.
- `TokenService`: HS256 JWT. The app won't start if the secret is missing or under 32 bytes.
- `SecurityConfig`: stateless, bearer tokens, HS256 only, issuer checked.
- `AccountPolicy`: the view/send rules.
- `GET /api/me/wallet`.
- `GlobalExceptionHandler`: ProblemDetail errors with a `code` field.

**Tests:** NOT RUN. There is still no Java runtime or Docker on this machine. 40 test runs in total: 35 test methods, and `AccountPolicyTest` runs 6 cases.
- `LoginTest` (9)
- `LoginConcurrencyTest` (1)
- `WalletAccessTest` (6)
- `IdorDemoTest` (2)
- `AccountPolicyTest` (6 cases)
- `JwtPropertiesTest` (4)
- The step 0 tests (12), updated for `pin_hash`.

**Original got wrong here:**
- `GET {userid}/balance` trusted the URL. `IdorDemoTest` runs a copy of that endpoint and shows a logged-in attacker reading a stranger's balance.
- "Phone inbuilt" auth with no server-side check and no limit on guesses.
- KYC/status fields existed but were never used.

**Design changes:**
- Password became a 6-digit PIN.
- New decisions D18 (lockout), D19 (permissions from the DB, not the token) and D20 (plain login service).
- D14 confirmed.
- Transfer error codes split into `ACCOUNT_INACTIVE` / `KYC_NOT_VERIFIED` / `RECEIVER_NOT_ALLOWED`.

**Bug fixed from step 0:** the seed script's comments contained `${…}` placeholder text. Flyway replaces placeholders inside comments too, so the migration would have failed with "No value provided for placeholder". The comments now avoid that syntax.

**Dependencies added (from the list approved before step 0):** `spring-boot-starter-validation`, `spring-boot-starter-security`, `spring-boot-starter-oauth2-resource-server`, `spring-security-test`.

**Not done yet:** the KYC rule for *sending* is implemented and unit-tested (`AccountPolicy.requireCanSendMoney`), but no endpoint calls it until the transfer endpoint exists (step 3).

### Step 3a: history API (2026-12-19)

The balance API (`GET /api/me/wallet`) was already built in step 1+2; nothing new there beyond a test that it agrees with history.

**Built:**
- `GET /api/me/history`: cursor pagination over `ledger_entries` using `ix_ledger_wallet_id`.
- `HistoryCursor`: opaque `v1:<id>`; anything we didn't issue is rejected.
- `DisplayNames`: `Ravi Kumar` → `Ravi K.`.
- `HistoryRepository`: plain SQL with `JdbcClient`; the phone is never selected.
- `BadRequestException`.
- `TestUsers.transfer(...)`: a test-only fixture that writes what a successful transfer leaves behind, until the real transfer endpoint exists.

**Tests:** NOT RUN. There is still no Java runtime or Docker on this machine. 18 new test methods (27 runs counting parameterized cases); 53 methods in the suite.
- `HistoryTest` (11): sent and received together newest first; the cursor walks every entry exactly once; a new transfer arriving mid-scroll causes no repeat; no phone or PII; only my entries whatever params are sent; someone else's cursor stays inside my history; newest `balanceAfter` equals the balance API; KYC-pending can view; inactive gets 403; bad cursor or limit gets 400; no token gets 401.
- `HistoryQueryPlanTest` (2): index scan on `ix_ledger_wallet_id`, no Sort, no Seq Scan; the plan is printed.
- `HistoryCursorTest` and `DisplayNamesTest`: unit tests.

**Original got wrong here:**
- `GET {userid}/history` had the same IDOR problem as the balance endpoint.
- There was no pagination.
- Querying the transactions table by sender alone would miss money received. Fixing that with `OR receiver = me` needs two indexes plus a merge, and still can't page cleanly. The ledger has one row per wallet change, so one index covers both directions.
- The notes never said what is shown about the other person.

**Design changes:**
- The history item field `counterparty: "Asha (******0002)"` became `counterpartyName: "Asha R."`, so no phone digits at all.
- D9 expanded; D21 (counterparty data) and D22 (JdbcClient for reads) added.

### Step 3b-naive: send money, the original way (2026-12-19)

**Built:**
- `POST /api/me/transfers`, written exactly like the notes: load both wallets, check `balance >= amount`, compute the new balances in Java, write them back (`Wallet.overwriteBalance`). **No locks**, deliberately: this breaks the CLAUDE.md locking rule until step 3b.
- Validation runs fully before any money is touched, in your order.
- Entities `WalletTransaction` and `LedgerEntry`.
- `RequestHash`, stored ready for step 4.
- A reused `Idempotency-Key` returns `409`; the unique constraint already prevents a double debit.
- `DisplayNames` moved to the `user` package.
- `TransferTestHook`, a test-only seam.
- No push notification.

**Tests:** NOT RUN. There is still no Java runtime or Docker on this machine. 15 new tests:
- `TransferTest` (12): one request at a time. Expected to pass.
- `TransferRaceTest` (1): deterministic. **Expected to fail** until step 3b.
- `TransferConcurrencyTest` (2): timing-based. **Expected to fail on most runs** until step 3b.

**Predicted failure** (a prediction, not observed). Asha has ₹100; two ₹80 sends are held together at the hook:
- Both requests read 100 and both pass the check. Both are recorded `SUCCESS`, each with its own ledger entry.
- Both write `balance = 20` (an absolute number computed in Java), and the second write erases the first (a lost update). Ravi's balance gets the same treatment: both write `0 + 80`.
- Result: balances say Asha ₹20 and Ravi ₹80, which *looks* right. But there are two `SUCCESS` rows, and the ledgers say Asha −₹60 and Ravi ₹160. ₹160 was "sent" while ₹80 moved.
- The `CHECK (balance >= 0)` never fires, because no single write is negative.

**Original got wrong here:** check-then-act with no lock, the receiver checked after the money logic, and the push notification in the middle of the money flow.

### Step 3b: prove the race, then fix it with ordered pessimistic locks (2026-12-19)

**Built:**
- `TransferService` now locks both wallet rows with `WalletRepository.lockById` (`@Lock(PESSIMISTIC_WRITE)`), lower id first. It sets `SET LOCAL lock_timeout`, checks the balance read under the lock, then calls `Wallet.debit`/`credit`.
- `Wallet.overwriteBalance` is removed.
- `findIdByUserId` returns only the id, so the locking query can't hand back a stale cached entity.
- `ConcurrencyFailureException` maps to `503 TRY_AGAIN`.
- `TransferTestHook` has two checkpoints: `afterFirstLock` and `betweenCheckAndWrite`.
- The naive code is frozen as test-only `NaiveTransfer` (plain SQL, same logic).

**Tests:** NOT RUN. There is still no Java runtime or Docker on this machine.
- `NaiveTransferProofTest` (2) **passes when the naive code breaks**. It covers 50 simultaneous sends (pool raised to 60 connections, barrier of 50) and A→B / B→A deadlocking with `SQLSTATE 40P01`. It prints a report.
- `TransferRaceTest` (3), now against the fixed service: two ₹80 sends give exactly one success; opposite transfers held after their first lock don't deadlock; a lock held longer than `lock-timeout` gives 503 and nothing stored.
- `TransferConcurrencyTest` (2): 50 untimed parallel sends, and 20 + 20 opposite transfers. Expected to pass now.

**Predicted naive result** (a prediction, not observed). The barrier makes it repeatable. 50 × ₹10 from ₹100, all reading ₹100 before anyone writes:
- **Outcomes:** 50 `SUCCESS`, where only 10 were affordable.
- **Asha:** balance ₹90, because every request wrote `10000 − 1000 = 9000`. Ledger −₹400.
- **Ravi:** balance ₹10, because every request wrote `0 + 1000`. Ledger ₹500.
- **What it means:** ₹500 recorded as sent from a ₹100 wallet, while only ₹10 actually moved.

**Original got wrong here:**
- NFR 3 said "follow concurrency" but named no mechanism.
- No lock order, so A→B and B→A can deadlock.
- No lock timeout, so a stuck transaction would pile up waiting requests, each holding a pooled connection.

**Design changes:** D2 now has the three-way comparison. CLAUDE.md gets the `lockById`-before-`debit`/`credit` rule.

### Step 4: idempotent send (2026-12-19)

**Built:**
- The flow in §4:
  1. look up (user, key) and replay if found;
  2. validate;
  3. claim the key with `INSERT … ON CONFLICT DO NOTHING RETURNING id`; if another request won, replay its result;
  4. lock wallets and move money;
  5. mark the claimed row `SUCCESS` or `FAILED`.
- A replay rebuilds the original response from stored rows (transaction, receiver name, ledger `balance_after`): same status code and body, plus `Idempotent-Replayed: true`.
- `request_hash` is now built from the request as sent (`TRANSFER|phone|amount`); same key with a different hash gets `422 IDEMPOTENCY_KEY_REUSED`.
- The `409 DUPLICATE_REQUEST` path is gone.
- `ApiException` now carries response headers.
- New test hook checkpoint: `afterKeyClaimed`.

**Tests:** NOT RUN. There is still no Java runtime or Docker on this machine. 10 new tests:
- `IdempotencyTest` (9): a retry gets a byte-for-byte identical body and money moves once; a different amount gets 422; a different receiver gets 422; insufficient funds is replayed even after the balance goes up, while a new key works; success is replayed after the receiver is deactivated; a rejected request doesn't use up the key; keys are scoped per user; 20 identical requests at once give 1 original and 19 replays; the same key with different amounts at once lets only one through.
- `TransferRaceTest.identicalTwinWaitsOnTheKeyThenReplaysTheWinner` (1): forces the `ON CONFLICT` wait path deterministically.

**Original got wrong here:** the notes had `unique (senderid, key)` and nothing else. Missing:
- what a retry gets back;
- the request fingerprint;
- atomic claiming, so two identical requests can't both pass;
- claiming the key before money moves, in the same transaction;
- checking the key before validation;
- which failures use up a key.

**Design changes:** D4 rewritten. D25 (check the key first), D26 (replay with the same status), D27 (which failures use up a key) added. The transfer API table and the §4 flow are updated.

### Step 5: notifications after commit, consistent errors (2026-12-19)

**Built:**
- `TransferService` publishes `TransferCompleted` on a new `SUCCESS` only (not `FAILED`, not replays).
- `TransferNotificationListener`: `@TransactionalEventListener(AFTER_COMMIT)` + `@Async`. Notifies sender and receiver separately; a failure is logged (ids plus exception type) and swallowed.
- `Notifier` interface with `LogNotifier`. Messages use short names and rupee text only, no phones.
- `GlobalExceptionHandler` rewritten on top of `ResponseEntityExceptionHandler`: one `ProblemDetail` shape and code for 400/404/405/415, and a catch-all 500 with `errorId`. The `DataIntegrityViolationException` handler is dropped (it falls into the logged catch-all).
- `SecurityProblemHandler`: JSON 401 (`UNAUTHENTICATED` / `INVALID_TOKEN`) and 403, keeping `WWW-Authenticate`.
- Config: `server.error.include-*: never`, `spring.mvc.log-request-details: false`, `show-sql: false`, Hibernate bind logging off, Postgres `logServerErrorDetail=false`.
- `logback-spring.xml` redacts JWT- and PAN-shaped text.

**Tests:** NOT RUN (no Java runtime or Docker on this machine). 16 new tests: `TransferNotificationTest` (6), `ErrorResponseTest` (9), `LogHygieneTest` (1). `LogHygieneTest`'s PIN check can in theory be flaky (a random 6-digit PIN could appear in unrelated log text).

**Original got wrong here:** "2) Push Notification" sits *before* "3) Check if user2 is a valid user", inside the transfer. Scenario: Asha sends ₹500 to a mistyped number. The push goes out ("₹500 sent") before the receiver check fails; the transfer is rejected, but Asha has already been told it worked. And with the push inside the locked section, a 3-second push timeout holds both wallet rows for 3 seconds. Every other transfer touching either wallet queues behind it, or hits the lock timeout. Errors: the notes say "with error handling" and nothing more: no status codes, no codes, no rule about what must not leak.

**Design changes:** D10 rewritten (async, at-most-once, crash analysis). D33 (error format), D34 (log hygiene). Error catalogue in §3.

### Step 6: PENDING timeout, top-up via a fake gateway, retry policy (2026-12-19)

**Built:**
- `V3__pending_timeout_index.sql`: partial index on `transactions(created_at) WHERE status = 'PENDING'`.
- `POST /api/me/topups` (202 + `Location`) and `GET /api/me/topups/{id}`. `TopUpService` with explicit `TransactionTemplate` boundaries: tx1 claims the key and inserts `PENDING`, commit, then `gateway.charge`.
- `FakePaymentGateway`: capture / decline / unreachable / never calls back. Rates come from config (made-up demo values). Callbacks arrive on a virtual thread after a random delay.
- Callback handling: amount check, CAS to `SUCCESS` then lock wallet + credit + ledger; CAS to `FAILED DECLINED`; duplicate → no-op; late capture → refund.
- `PendingTimeoutSweeper`: `FOR UPDATE SKIP LOCKED` + CAS, every 10s, via `SchedulingConfigurer` (off in the test profile; tests call `sweepOnce()`).
- `TransientRetry`: retries 40P01/40001 only, from outside the transaction. Used around transfers, top-up transactions and the sweeper.
- `IdempotencyHeaders.requireValid` is shared by both money endpoints. `RequestHash.topUp`. `AccountPolicy.requireCanTopUp`.
- Test seam `PendingTestHook` (`afterCaptureClaimed`, `afterSweepLocked`).
- Test doubles in `TestDoubles` (scripted gateway, recording notifier). They are shared so all test classes keep one Spring context.

**Tests:** NOT RUN (same reason). 22 new tests:
- `TopUpTest` (13)
- `PendingSweeperRaceTest` (3): callback frozen mid-commit → the sweeper skips it without waiting; sweeper frozen holding the lock → the callback waits, then loses and refunds; 30 top-ups × (callback ‖ 5 sweepers) → the status always matches the money.
- `TransientRetryTest` (6, plain unit tests).

**Original got wrong here:**
1. "Update the transaction status within specified time (like 1 min) else mark failed" gives no mechanism and no rule for a tie. Scenario: the gateway's success callback lands at 59.9s, the timer fires at 60.0s. Both read `PENDING`; the callback credits ₹1,000 and writes `SUCCESS`; the timer writes `FAILED`. The user sees "failed" with ₹1,000 extra in the wallet, and support refunds the card too.
2. It applied the rule to transfers, which never need it (D5).
3. "Retries has to be idempotent" doesn't say *what* to retry. Retrying "insufficient funds" can't succeed; retrying a gateway charge without our transaction id as the merchant order id charges twice.

**Design changes:** D28–D32. Top-up flow and race table in §4. API sections for top-ups. Changes table. CLAUDE.md rules: CAS for status, no external calls inside a transaction, retry only via `TransientRetry`.

### Step 7: first real run, happy flow, edge-case probing (2026-12-19)

**Environment:** Homebrew's `openjdk@21` was already installed (not linked); installed Colima + Docker CLI.
First compile ever of steps 0–6.

**Tests:** RUN. `./mvnw test`: **139 passed, 0 failed, 0 skipped**, 4 consecutive runs (~24s each).
Steps 0–6 above say "NOT RUN": that was true when written; they all pass now.

**Happy flow (live app, `dev` profile, curl):** login → balance → Asha sends Ravi ₹250 (201) → same key
replayed (201, same body, `Idempotent-Replayed: true`, money moved once) → both pushes logged after
commit → Ravi tops up ₹1,000 (202 PENDING → SUCCESS in ~0.3s via fake-gateway callback) → history shows
top-up, received transfer and seed, newest first, short names only.

**Live edge cases that behaved:** 60 parallel opposite transfers (all 201, 0 deadlock retries); 10 identical
requests (1 original + 9 replays); key reused with a new amount (422); a transfer's key reused for a
top-up (422); 40 parallel top-ups (35 SUCCESS, 4 DECLINED, 2 GATEWAY_UNAVAILABLE, 2 TIMED_OUT by the sweeper
~60s later); `balance == SUM(ledger)` on every wallet and total money == seed + successful top-ups;
`alg=none`/garbage/missing token → JSON 401; inactive login → 403; KYC-pending send → 403; bad path/method/
media type/cursor/limit → right 4xx with a code; server log had no JWT, PIN, phone or stack trace.

**Issues found and fixed:**
1. `SecurityProblemHandler` didn't compile (missing `throws ServletException`).
2. Seed script never received the PIN: Flyway 11 doesn't replace a placeholder right after a `$`
   (`$q$${seed_pin}`), proven with Flyway's own reader. Also Spring Boot strips `_` from map keys unless
   bracketed (`[seed_pin]`), which broke `application-dev.yml`. All 103 DB tests failed until fixed.
3. Lock timeout inside `JdbcTemplate` returned 500 instead of 503 (D35). New test
   `twinStuckWaitingOnTheKeyGets503NotInternalError` reproduced it on the idempotency-key wait, then passed.
4. `amountPaise: 1.5` moved 1 paise; `"100"` and `1e3` accepted (D36). New parameterized test.

**Investigated, not a bug:** the claim INSERT's foreign-key checks take `FOR KEY SHARE` on both wallets;
reproduced in psql that this deadlocks against a plain `FOR UPDATE` even with id ordering. Our code is safe
because Hibernate's `PESSIMISTIC_WRITE` on Postgres emits `FOR NO KEY UPDATE` (confirmed from the SQL log).
Guard test `transfersBothPastTheKeyClaimDoNotDeadlockOnForeignKeyLocks` added.

**Open issues (need your decision):** no top-up maximum (overflow top-up got captured, callback crashed,
`TIMED_OUT`, no refund); no reconciliation for captured-but-not-credited top-ups. See open questions.
Minor/accepted: unknown JSON fields ignored and a 1 MB body accepted (no body size limit).

**Original got wrong here:** nothing new in the notes; the bugs above are in our implementation. Lesson
worth saying in an interview: three of the four bugs were invisible to reading the code and only showed up
when real Postgres, real Flyway and real Jackson ran.

### Step 8: top-up cap (₹1 lakh) and reconciliation (2026-12-20)

**Tests:** RUN. `./mvnw test`: **151 passed, 0 failed, 0 skipped**, 3 consecutive runs. (First run: 1 failure,
`SeedDataTest.everyWalletBalanceEqualsSumOfItsLedgerEntries`, caused by the new overflow test forcing a wallet
balance with no ledger entry; fixed by restoring the balance from the ledger in `@AfterEach`.)

**Built:**
- `wallet.topup.max-amount-paise: 10000000`; `TopUpService.start` rejects larger amounts with
  `422 TOPUP_LIMIT_EXCEEDED` + `maxAmountPaise` before claiming the key (D37).
- `PaymentGateway.status(id)` → `PaymentStatus(NOT_FOUND | PROCESSING | CAPTURED | DECLINED, amountPaise)`.
  The fake gateway now remembers every payment (PROCESSING until its delay ends), and its "never calls back"
  case is now "CAPTURED, callback lost"; `status()` is unreachable at the same rate as `charge()`.
- `TopUpService.reconcile(id)` → `ReconcileResult`. `PendingTimeoutSweeper` now selects candidates in a short
  `SKIP LOCKED` transaction and reconciles each outside any transaction; it stops the round when the gateway
  is unreachable and isolates per-row failures (D38).
- `PendingTestHook.afterSweepLocked` → `afterTimeoutClaimed`.

**New tests:** `ReconcileTest` (9): lost callback + CAPTURED → credited; DECLINED; NOT_FOUND → TIMED_OUT;
PROCESSING past 60s stays PENDING then credits next round; amount mismatch → stays PENDING; gateway unreachable
→ rows stay PENDING and the round stops; **step-7 overflow reproduced** (callback crashes with
`ArithmeticException`, reconcile → `CREDIT_FAILED`, refunded exactly once, second run no-op); late callback after
reconcile credited → no-op; finished row is not sent to the gateway. `TopUpTest` (+2): exactly ₹1 lakh accepted;
₹1 lakh + 1 paise and `Long.MAX_VALUE` → 422, no row, no charge. `PendingSweeperRaceTest` (+1): 30 top-ups the
gateway says CAPTURED × (callback ‖ 5 sweepers) → every one SUCCESS with exactly 1 ledger entry, no refunds.

**Live run (dev profile, real fake gateway):** 10,000,001 paise (₹1 lakh + 1 paise) and `Long.MAX_VALUE` → 422; exactly ₹1 lakh →
202. 60 parallel ₹100 top-ups → 53 SUCCESS, 5 DECLINED, 2 GATEWAY_UNAVAILABLE. Of the 53, **4 had lost callbacks
and were credited by reconciliation** (log: `gatewayState=CAPTURED result=CREDITED`); under step 6 they would have
ended `TIMED_OUT` with the money kept by the gateway. 0 rows left PENDING; `balance == SUM(ledger)` on every
wallet; total balance == seed + successful top-ups (12,330,000 paise).

**Original got wrong here:** "mark failed if not done in 1 minute" treats silence as failure. For money that
comes from outside, silence means "unknown". Scenario: user tops up ₹500, bank debits them, the gateway's webhook
is lost → at 60s the row is marked FAILED → the app says "failed", the bank statement says −₹500, and no process
will ever refund or credit it. The notes also had no top-up limit, which is how the overflow happened.

**Design changes:** D37, D38; D28 marked superseded; top-up API, error catalogue, flow diagram and race table
in §3/§4; open questions updated; changes table.

### Step 9: durable refund retry (2026-12-20)

**Tests:** RUN. `./mvnw test`: **163 passed, 0 failed, 0 skipped**, 3 consecutive runs, all green first time.

**Built:**
- `V4__durable_refunds.sql`: `refund_status`, `refund_requested_at`, `refund_completed_at`, `refund_attempts`,
  `refund_next_attempt_at` on `transactions`, with check constraints and a partial "due" index.
- `RefundService`: `requestInCurrentTx` (refuses to run outside a transaction), `attemptNow` (fast path after
  commit, never throws), `retryDueOnce` (claim with lease → `gateway.refund` → `DONE` / backoff / `MANUAL`),
  scheduled via `SchedulingConfigurer` (`wallet.topup.refund.*`; off in tests).
- `TopUpService`: late capture and `CREDIT_FAILED` now record the refund in the failing transaction and call
  `attemptNow` after commit, instead of calling `gateway.refund()` directly. Results renamed
  `LATE_CAPTURE_REFUND_REQUESTED` and `CREDIT_FAILED_REFUND_REQUESTED`, because "requested" is what we know.
- `PaymentGateway.refund` documented as idempotent by transaction id; the fake now dedupes refunds and fails
  them at the unreachable rate. `TopUpResponse` gained `refundStatus`.

**New tests:** `RefundTest` (9): late capture → `DONE`, 1 call, visible via `get`; duplicate late callback → no
second refund; gateway fails on the fast path → `PENDING`, backed off, not retried early, paid when due; **crash
after commit before the gateway call** (state recreated on disk) → retrier pays it; crash mid-call → not retried
until the lease expires; 10th failure → `MANUAL`, no further calls; 20 owed refunds × 5 parallel workers → each paid
exactly once; requesting outside a transaction → refused; DB refuses a refund on a `SUCCESS` top-up.
`RefundPropertiesTest` (3): backoff doubles, caps, never overflows; bad config rejected. `ReconcileTest` now also
checks the `CREDIT_FAILED` refund ends `DONE`.

**Live run (dev profile):** V4 applied on startup; 30 top-ups behaved as before (24 SUCCESS, 5 DECLINED,
1 GATEWAY_UNAVAILABLE, `refundStatus: null`). Then, to simulate a crash after commit, I set 3 FAILED rows to
`refund_status = PENDING` in psql: the scheduled retrier paid all 3 within one round (`attempt=1`, `DONE`).
Not seen live: a real late capture. The fake gateway's `status()` always tells the truth, and the ₹1 lakh cap
stops the overflow, so live runs can't produce one; the tests cover those paths.

**Original got wrong here:** the notes have no refund concept. Scenario: a ₹500 capture arrives after the 1-minute
timeout; the original either credits it (user told "failed", then money appears; if they retried, credited twice) or
drops it (user charged for nothing). And if the refund call itself fails, nothing in the design notices.

**Design changes:** D39; `transactions` refund columns; `refundStatus` in the top-up API; top-up flow diagram; open
questions and changes table; CLAUDE.md rule for refunds.

### Step 10: one-page manual test console (2026-12-20)

**Tests:** RUN. `./mvnw test`: **167 passed, 0 failed, 0 skipped**. New `TestConsoleAccessTest` (4): `/index.html`
loads without a token; `/` forwards to it; `/other.html`, `/api/me/wallet` and `POST /index.html` still get 401; the
page never touches `localStorage`, `sessionStorage` or `document.cookie`.

**Built:** `src/main/resources/static/index.html`: two user panels (log in, balance, send, top up with status polling,
keyset history with first/previous/next), a raw response log (status, `code`, key headers, body), "Retry with same
key", "Fire 20 sends at once" per panel, and "Fire 20 sends, 10 each way". `SecurityConfig` permits `GET /` and
`GET /index.html` only (D40).

**Verified live:** `/` and `/index.html` → 200 without a token, `/other.html` → 401; in headless Chrome the script ran
and built both panels. **Not verified:** clicking through the page (no browser automation available this session).
Every call it makes goes to endpoints already exercised with curl in the manual runs.

**Caveat worth knowing:** browsers allow about 6 connections per host over HTTP/1.1, so "20 at once" from the page
means up to ~6 truly concurrent requests with the rest queued in the browser. The curl loops in the manual guide are
fully parallel.

**Original got wrong here:** nothing in the notes covers a client. The relevant lesson is the `{userid}` URL
design (D7): with `/api/me` the page can't show or move another user's money even if someone edits its JavaScript.

**Design changes:** D40; the README points to the console.
