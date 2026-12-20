package com.example.wallet;

import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Creates a fresh user + wallet with a random phone and PIN, so tests never fight over
 * shared seed users (e.g. one test locking Asha out while another logs her in).
 * The opening balance gets a SEED transaction + ledger entry, so "balance = SUM(ledger)" stays true.
 */
public final class TestUsers {

    public record TestUser(long id, String phone, String pin, long walletId) {

        /** A PIN that is guaranteed to be wrong for this user. */
        public String wrongPin() {
            char first = pin.charAt(0) == '9' ? '0' : (char) (pin.charAt(0) + 1);
            return first + pin.substring(1);
        }
    }

    private TestUsers() {
    }

    public static TestUser create(JdbcTemplate jdbc, String kycStatus, String status, long balancePaise) {
        return create(jdbc, "Test User", kycStatus, status, balancePaise);
    }

    public static TestUser create(JdbcTemplate jdbc, String name, String kycStatus, String status, long balancePaise) {
        ThreadLocalRandom random = ThreadLocalRandom.current();
        String phone = "7" + String.format("%09d", random.nextInt(1_000_000_000));
        String pin = String.format("%06d", random.nextInt(1_000_000));

        // bcrypt cost 4 (the minimum) keeps tests fast; BCryptPasswordEncoder verifies any cost.
        long userId = jdbc.queryForObject("""
                INSERT INTO users (name, phone, pin_hash, kyc_status, status)
                VALUES (?, ?, crypt(?, gen_salt('bf', 4)), ?, ?)
                RETURNING id""", Long.class, name, phone, pin, kycStatus, status);
        long walletId = jdbc.queryForObject(
                "INSERT INTO wallets (user_id, balance_paise) VALUES (?, ?) RETURNING id",
                Long.class, userId, balancePaise);
        if (balancePaise > 0) {
            long txnId = jdbc.queryForObject("""
                    INSERT INTO transactions (type, status, to_wallet_id, amount_paise, initiated_by,
                                              idempotency_key, request_hash, completed_at)
                    VALUES ('SEED', 'SUCCESS', ?, ?, ?, ?, repeat('0', 64), now())
                    RETURNING id""", Long.class, walletId, balancePaise, userId, "seed-wallet-" + walletId);
            jdbc.update("""
                    INSERT INTO ledger_entries (transaction_id, wallet_id, amount_paise, balance_after_paise)
                    VALUES (?, ?, ?, ?)""", txnId, walletId, balancePaise, balancePaise);
        }
        return new TestUser(userId, phone, pin, walletId);
    }

    public static TestUser active(JdbcTemplate jdbc, long balancePaise) {
        return create(jdbc, "VERIFIED", "ACTIVE", balancePaise);
    }

    public static TestUser named(JdbcTemplate jdbc, String name, long balancePaise) {
        return create(jdbc, name, "VERIFIED", "ACTIVE", balancePaise);
    }

    /**
     * TEST FIXTURE, not the real transfer logic (that is step 3, with row locks and idempotency).
     * Writes what a successful transfer leaves behind: both balances, one TRANSFER row, and two
     * ledger entries (-amount, +amount) with the balance after each.
     */
    public static long transfer(JdbcTemplate jdbc, TestUser from, TestUser to, long amountPaise) {
        long fromBalance = jdbc.queryForObject(
                "UPDATE wallets SET balance_paise = balance_paise - ? WHERE id = ? RETURNING balance_paise",
                Long.class, amountPaise, from.walletId());
        long toBalance = jdbc.queryForObject(
                "UPDATE wallets SET balance_paise = balance_paise + ? WHERE id = ? RETURNING balance_paise",
                Long.class, amountPaise, to.walletId());
        long txnId = jdbc.queryForObject("""
                INSERT INTO transactions (type, status, from_wallet_id, to_wallet_id, amount_paise,
                                          initiated_by, idempotency_key, request_hash, completed_at)
                VALUES ('TRANSFER', 'SUCCESS', ?, ?, ?, ?, ?, repeat('0', 64), now())
                RETURNING id""", Long.class,
                from.walletId(), to.walletId(), amountPaise, from.id(), "test-" + UUID.randomUUID());
        jdbc.update("""
                INSERT INTO ledger_entries (transaction_id, wallet_id, amount_paise, balance_after_paise)
                VALUES (?, ?, ?, ?), (?, ?, ?, ?)""",
                txnId, from.walletId(), -amountPaise, fromBalance,
                txnId, to.walletId(), amountPaise, toBalance);
        return txnId;
    }

    public static long balance(JdbcTemplate jdbc, TestUser user) {
        return jdbc.queryForObject("SELECT balance_paise FROM wallets WHERE id = ?", Long.class, user.walletId());
    }

    /** What the wallet SHOULD hold according to its ledger. Must always equal balance(). */
    public static long ledgerSum(JdbcTemplate jdbc, TestUser user) {
        return jdbc.queryForObject(
                "SELECT COALESCE(SUM(amount_paise), 0) FROM ledger_entries WHERE wallet_id = ?", Long.class, user.walletId());
    }
}
