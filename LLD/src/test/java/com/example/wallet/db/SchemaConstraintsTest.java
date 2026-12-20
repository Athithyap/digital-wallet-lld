package com.example.wallet.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.wallet.IntegrationTest;
import java.sql.SQLException;
import java.util.UUID;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.annotation.Transactional;

/**
 * Proves the database itself rejects bad data, even if Java code has a bug.
 * Uses plain SQL on purpose: we are testing the schema, not JPA.
 * Each test runs in a transaction that is rolled back afterwards (@Transactional).
 */
@Transactional
class SchemaConstraintsTest extends IntegrationTest {

    // Postgres SQLSTATE codes
    private static final String CHECK_VIOLATION = "23514";
    private static final String UNIQUE_VIOLATION = "23505";

    // ---- wallets ----------------------------------------------------------------------

    @Test
    void walletBalanceCannotGoNegative() {
        long walletId = createWallet(createUser(), 100);

        assertViolates(
                () -> jdbc.update("UPDATE wallets SET balance_paise = balance_paise - 101 WHERE id = ?", walletId),
                CHECK_VIOLATION, "ck_wallets_balance_non_negative");
    }

    @Test
    void walletBalanceCanBeExactlyZero() {
        long walletId = createWallet(createUser(), 100);

        jdbc.update("UPDATE wallets SET balance_paise = balance_paise - 100 WHERE id = ?", walletId);

        assertThat(jdbc.queryForObject("SELECT balance_paise FROM wallets WHERE id = ?", Long.class, walletId))
                .isZero();
    }

    @Test
    void userCannotHaveTwoWallets() {
        long userId = createUser();
        createWallet(userId, 0);

        assertViolates(() -> createWallet(userId, 0), UNIQUE_VIOLATION, "uk_wallets_user");
    }

    // ---- transactions -----------------------------------------------------------------

    @Test
    void transactionAmountMustBePositive() {
        long userId = createUser();
        long walletId = createWallet(userId, 0);

        assertViolates(() -> insertTopup(userId, walletId, 0, "k-zero"),
                CHECK_VIOLATION, "ck_transactions_amount_positive");
        // (Postgres aborts the transaction after an error, so the -1 case gets its own test.)
    }

    @Test
    void transactionAmountCannotBeNegative() {
        long userId = createUser();
        long walletId = createWallet(userId, 0);

        assertViolates(() -> insertTopup(userId, walletId, -500, "k-negative"),
                CHECK_VIOLATION, "ck_transactions_amount_positive");
    }

    @Test
    void sameUserCannotReuseIdempotencyKey() {
        long userId = createUser();
        long walletId = createWallet(userId, 0);
        insertTopup(userId, walletId, 1000, "same-key");

        assertViolates(() -> insertTopup(userId, walletId, 1000, "same-key"),
                UNIQUE_VIOLATION, "uk_transactions_idempotency");
    }

    @Test
    void differentUsersMayUseTheSameIdempotencyKey() {
        long alice = createUser();
        long bob = createUser();

        insertTopup(alice, createWallet(alice, 0), 1000, "shared-key");
        insertTopup(bob, createWallet(bob, 0), 1000, "shared-key");

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM transactions WHERE idempotency_key = 'shared-key'", Long.class))
                .isEqualTo(2);
    }

    @Test
    void cannotTransferToYourOwnWallet() {
        long userId = createUser();
        long walletId = createWallet(userId, 1000);

        assertViolates(() -> jdbc.update("""
                        INSERT INTO transactions (type, status, from_wallet_id, to_wallet_id, amount_paise,
                                                  initiated_by, idempotency_key, request_hash)
                        VALUES ('TRANSFER', 'SUCCESS', ?, ?, 100, ?, 'self', ?)""",
                        walletId, walletId, userId, hash()),
                CHECK_VIOLATION, "ck_transactions_not_self");
    }

    // ---- ledger -----------------------------------------------------------------------

    @Test
    void ledgerEntryCannotBeZero() {
        long userId = createUser();
        long walletId = createWallet(userId, 0);
        long txnId = insertTopup(userId, walletId, 1000, "k-ledger");

        assertViolates(() -> jdbc.update("""
                        INSERT INTO ledger_entries (transaction_id, wallet_id, amount_paise, balance_after_paise)
                        VALUES (?, ?, 0, 0)""", txnId, walletId),
                CHECK_VIOLATION, "ck_ledger_amount_non_zero");
    }

    // ---- helpers ----------------------------------------------------------------------

    /** Runs the statement and checks Postgres rejected it with the given SQLSTATE and constraint. */
    private static void assertViolates(ThrowingCallable statement, String sqlState, String constraint) {
        assertThatThrownBy(statement)
                .isInstanceOf(DataIntegrityViolationException.class)
                .satisfies(ex -> {
                    SQLException sqlEx = findSqlException(ex);
                    assertThat(sqlEx.getSQLState()).isEqualTo(sqlState);
                    assertThat(sqlEx.getMessage()).contains(constraint);
                });
    }

    private static SQLException findSqlException(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            if (t instanceof SQLException sql) {
                return sql;
            }
        }
        throw new AssertionError("No SQLException in cause chain", ex);
    }

    private long createUser() {
        String phone = "8" + String.format("%09d", Math.floorMod(UUID.randomUUID().getLeastSignificantBits(), 1_000_000_000L));
        return jdbc.queryForObject("""
                INSERT INTO users (name, phone, pin_hash, kyc_status, status)
                VALUES ('Test User', ?, 'not-a-real-hash', 'VERIFIED', 'ACTIVE')
                RETURNING id""", Long.class, phone);
    }

    private long createWallet(long userId, long balancePaise) {
        return jdbc.queryForObject(
                "INSERT INTO wallets (user_id, balance_paise) VALUES (?, ?) RETURNING id",
                Long.class, userId, balancePaise);
    }

    private long insertTopup(long userId, long walletId, long amountPaise, String idempotencyKey) {
        return jdbc.queryForObject("""
                INSERT INTO transactions (type, status, to_wallet_id, amount_paise,
                                          initiated_by, idempotency_key, request_hash)
                VALUES ('TOPUP', 'SUCCESS', ?, ?, ?, ?, ?)
                RETURNING id""", Long.class, walletId, amountPaise, userId, idempotencyKey, hash());
    }

    private static String hash() {
        return "0".repeat(64);
    }
}
