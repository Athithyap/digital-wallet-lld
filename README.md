# Digital Wallet (LLD practice project)

A simulated digital wallet built from a low-level-design interview exercise: log in with a phone number and
PIN, check your balance, send money to another user, top up through a (fake) payment gateway, and browse your
history.

The goal isn't features, it's **correctness under real conditions**: concurrent transfers, retried requests,
lost gateway callbacks and crashes at the worst moment. Every design decision is written down, along with
what the original interview design got wrong and why.

The project lives in [`LLD/`](LLD/).

## Stack

Java 21 · Spring Boot 3.5 · Spring MVC on virtual threads · Spring Data JPA (Hibernate) · Flyway ·
PostgreSQL · Testcontainers

Deliberately blocking (MVC + JDBC), not reactive: virtual threads make blocking calls cheap, and the code
stays simple to reason about.

## What it does

| Endpoint | What |
|---|---|
| `POST /api/auth/login` | Phone + 6-digit PIN → JWT. Wrong PINs lock the account for a while |
| `GET /api/me/wallet` | My balance |
| `POST /api/me/transfers` | Send money by phone number. Needs an `Idempotency-Key` |
| `POST /api/me/topups` · `GET /api/me/topups/{id}` | Top up (max ₹1,00,000), then poll its status. Needs an `Idempotency-Key` |
| `GET /api/me/history` | My history, newest first, cursor-paginated |

Every endpoint works on the caller's own account (`/api/me/...`, user taken from the token), so there's no
user id in any URL to tamper with.

## Design highlights

- **Money is a `long` in paise** (₹1 = 100 paise): never floating point, never rupees.
- **Ledger plus cached balance.** Every balance change writes ledger entries in the same transaction, and
  `balance == SUM(ledger)` is checked by the tests.
- **No lost updates, no deadlocks.** Both wallets are locked (`SELECT … FOR UPDATE`) in ascending id order
  before any balance changes.
- **Idempotent money movement.** The key is claimed with `INSERT … ON CONFLICT DO NOTHING` in the same
  transaction as the money. A retry replays the original response; reusing a key with a different body gets
  `422`.
- **Status changes by compare-and-set only** (`UPDATE … WHERE status = 'PENDING'`), so a gateway callback and
  the timeout job can never both win.
- **Silence isn't failure.** A top-up with no callback after 60s is reconciled against the gateway's own record
  instead of being failed blindly.
- **Durable refunds.** A refund owed is written in the same transaction that fails the top-up, then retried
  with a lease and backoff until the gateway confirms it.
- **Side effects after commit.** Notifications run asynchronously after commit. The gateway is never called
  inside a DB transaction.
- **Consistent errors.** RFC 7807 `problem+json` with a stable `code`, no stack traces, and no PIN or token
  in the logs.

The full reasoning, with rejected alternatives and failure scenarios, is in
[`LLD/DESIGN.md`](LLD/DESIGN.md).

## Run it

You need Java 21 and Docker (Testcontainers starts Postgres for you).

```bash
cd LLD
./mvnw test                     # integration tests against a real Postgres

# Run locally with seeded users (the database is thrown away when the app stops)
export WALLET_SEED_PIN=$(printf '%06d' $((RANDOM % 1000000)))
export WALLET_JWT_SECRET=$(openssl rand -base64 48)
SPRING_PROFILES_ACTIVE=dev ./mvnw spring-boot:test-run
```

Then open <http://localhost:8080/> for a one-page test console: two user panels side by side, raw error
responses, and buttons to retry with the same idempotency key or fire 20 sends at once.

Secrets come only from environment variables; there are no defaults in config. Seed users are
`9000000001` to `9000000004`, all with `WALLET_SEED_PIN`.

## Docs

| File | What's in it |
|---|---|
| [`LLD/DESIGN.md`](LLD/DESIGN.md) | Entities, APIs, flows, the decisions log, changes from the original, step-by-step build log |
| [`LLD/docs/original-design.md`](LLD/docs/original-design.md) | The original interview notes, kept unchanged as the baseline |
| [`LLD/docs/prompts.md`](LLD/docs/prompts.md) | The main prompts used to build the project with Claude Code, in order |
| [`LLD/CLAUDE.md`](LLD/CLAUDE.md) | The project's hard rules (money, locking, idempotency, retries, secrets) |

## Not in scope

Sign-up, OTP, multi-currency, a real payment gateway or push provider, transfer limits, and refunds on
customer request.
