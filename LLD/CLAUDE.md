# Digital Wallet (LLD practice project)

A simulated digital wallet: login, balance, peer transfers, top-ups, history.
The design is in `DESIGN.md`; the original interview notes are in `docs/original-design.md`
(never edit that file — it is the baseline we compare against).

## Stack

Java 21, Spring Boot 3.5.x, **Spring MVC on virtual threads** (`spring.threads.virtual.enabled=true`),
Spring Data JPA, Flyway, PostgreSQL, Testcontainers.

This project is deliberately **not** reactive. The global "reactive end to end" rule does
not apply here: blocking JDBC/JPA calls are expected. Do not add WebFlux or Reactor.

## Hard rules

- **Money is always a `long` in paise** (₹1 = 100 paise). Column type `BIGINT`, field names
  end in `Paise` (`amountPaise`, `balancePaise`). Never `double`, `float`, `BigDecimal`,
  `int`, or rupees anywhere — not in entities, DTOs, JSON, tests, or SQL.
- **Secrets come from environment variables only.** DB URL/user/password, JWT secret, seed
  PIN. No defaults for secrets in `application.yml`; no secrets in tests (Testcontainers
  provides the DB, tests generate their own JWT secret).
- **Every money-moving endpoint is idempotent**: require `Idempotency-Key`, look up (user, key)
  first and replay, claim the key with `INSERT … ON CONFLICT DO NOTHING` in the SAME DB
  transaction as the money movement, and store a request hash so a reused key with a different
  body gets `422`.
- **Ask before adding any dependency** — including test-only ones and Maven plugins. Name
  the artifact, why it's needed, and the no-dependency alternative.
- **Schema changes only through Flyway** (`src/main/resources/db/migration/V<n>__*.sql`).
  Never edit a migration that has been applied; add a new one. `spring.jpa.hibernate.ddl-auto=validate`.
- **The current user always comes from the security context**, never from a path or body
  parameter. Endpoints for the caller live under `/api/me/...`; get the id with
  `CurrentUser.id(jwt)`. Check permissions with `AccountPolicy` on a User freshly loaded from
  the DB, never from token claims.
- Wallet rows touched by a money movement are locked with `SELECT … FOR UPDATE` in
  ascending wallet id order. Every balance change writes ledger entries in the same DB
  transaction. Concretely: get ids with `WalletRepository.findIdByUserId`, lock with
  `lockById` (lower id first), and only then call `Wallet.debit`/`credit`. Never load the Wallet
  entity before locking it in the same transaction (Hibernate would return the stale cached copy).
- **A transaction leaves `PENDING` only by compare-and-set**: `UPDATE transactions SET status = … WHERE id = ? AND
  status = 'PENDING'`, and act only if it updated 1 row. Never load-check-save a status. (Top-ups: the key claim is
  its own transaction; the money movement is guarded by this CAS instead.)
- **Silence is not failure for outside money.** A stale `PENDING` top-up is resolved only from
  `gateway.status` (`TopUpService.reconcile`): fail it as `TIMED_OUT` only on `NOT_FOUND`; never fail a row
  while a capture could still land with no one to refund it.
- **A refund is a debt written to disk first.** Never call `gateway.refund()` directly: call
  `RefundService.requestInCurrentTx` inside the transaction that marks the top-up `FAILED`, then `attemptNow`
  after commit. The retrier owns everything after that.
- **Never call an external system (gateway, push) inside a DB transaction.** Commit first, then call; for
  after-commit side effects publish an event and use `@TransactionalEventListener(AFTER_COMMIT)`.
- **Retry only through `TransientRetry`**, wrapped OUTSIDE the transaction, and only for deadlock/serialization
  SQLSTATEs. Never retry business outcomes (insufficient funds, validation) or lock timeouts.
- **Errors**: throw an `ApiException` subclass with a stable `code`. Never put exception messages or input
  values into a response. Never log a PIN, PAN, token or a full request body.
- Lock wallets only via `lockById` (Hibernate emits `FOR NO KEY UPDATE`). Never a native `FOR UPDATE` on
  `wallets`: it conflicts with the FK `FOR KEY SHARE` locks that inserts take, and deadlocks.
- No `synchronized` around blocking I/O (pins virtual threads on Java 21).
- `spring.jpa.open-in-view=false`.
- No Lombok; use records for DTOs.
- Never commit, push, or open a PR unless asked.

## Commands

- This machine: Java is Homebrew `openjdk@21` (not on PATH) and Docker is Colima. Before Maven commands:
  `export JAVA_HOME=/opt/homebrew/opt/openjdk@21 DOCKER_HOST=unix://$HOME/.colima/default/docker.sock
  TESTCONTAINERS_DOCKER_SOCKET_OVERRIDE=/var/run/docker.sock` (and `colima start` if it's stopped).
- Tests: `./mvnw test` (needs Docker running for Testcontainers)
- Run locally (Postgres via Testcontainers, seeded):
  `SPRING_PROFILES_ACTIVE=dev WALLET_SEED_PIN=... WALLET_JWT_SECRET=... ./mvnw spring-boot:test-run`
- Or against docker-compose: fill `.env` from `.env.example`, `set -a; source .env; set +a`,
  `docker compose up -d`, then `SPRING_PROFILES_ACTIVE=dev ./mvnw spring-boot:run`.
- Seed data lives in `db/seed/` (dev/test profiles only). Never put seed data in `db/migration/`.

## How each step ends (do all five, every step)

1. **Run the tests** (`./mvnw test`) and show the real result. If anything fails or was
   skipped, say so — don't move on silently.
2. **Walk through the code** that changed: file by file, what it does and why, in plain
   language. The reader has about 2 years of experience — explain terms like "row lock",
   "keyset pagination", or "idempotency" the first time they appear, with a small example.
3. **What the original design got wrong for this part** — compare with
   `docs/original-design.md`, with a concrete scenario (inputs → what breaks).
4. **Update `DESIGN.md`**: append to the Step log; update entities/APIs/decisions log if
   anything changed.
5. **Ask 3 interview questions** about this step (mix of "why", "what if", and "how would
   you scale/change it"). Wait for answers before starting the next step.

Keep explanations short and simple. Lead with the answer.
