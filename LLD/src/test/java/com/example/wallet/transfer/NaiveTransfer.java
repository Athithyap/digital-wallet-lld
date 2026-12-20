package com.example.wallet.transfer;

import com.example.wallet.TestUsers.TestUser;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * FROZEN COPY of step 3b-naive, kept only so the bug stays provable after the fix.
 * Same logic as the original notes: read both balances, check, write new balances computed in
 * Java. No locks. Plain SQL instead of JPA, with the same effect: every UPDATE writes an absolute
 * number ("SET balance_paise = 9000"), and the sender is updated before the receiver.
 *
 * DO NOT USE OUTSIDE NaiveTransferProofTest.
 */
final class NaiveTransfer {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;

    /** Called after the balance check passed, before anything is written. */
    Runnable afterCheck = () -> { };
    /** Called after the sender's row is updated (and so locked), before the receiver's. */
    Runnable betweenUpdates = () -> { };

    NaiveTransfer(JdbcTemplate jdbc, TransactionTemplate tx) {
        this.jdbc = jdbc;
        this.tx = tx;
    }

    String send(TestUser from, TestUser to, long amountPaise) {
        return tx.execute(status -> {
            long fromBalance = balance(from);   // "select * from wallet where userid = sender"
            long toBalance = balance(to);

            if (fromBalance < amountPaise) {    // "Transfer amount <= wallet balance"
                insertTransaction(from, to, amountPaise, "FAILED", "INSUFFICIENT_FUNDS");
                return "FAILED";
            }
            afterCheck.run();

            jdbc.update("UPDATE wallets SET balance_paise = ? WHERE id = ?", fromBalance - amountPaise, from.walletId());
            betweenUpdates.run();
            jdbc.update("UPDATE wallets SET balance_paise = ? WHERE id = ?", toBalance + amountPaise, to.walletId());

            long txnId = insertTransaction(from, to, amountPaise, "SUCCESS", null);
            jdbc.update("""
                    INSERT INTO ledger_entries (transaction_id, wallet_id, amount_paise, balance_after_paise)
                    VALUES (?, ?, ?, ?), (?, ?, ?, ?)""",
                    txnId, from.walletId(), -amountPaise, fromBalance - amountPaise,
                    txnId, to.walletId(), amountPaise, toBalance + amountPaise);
            return "SUCCESS";
        });
    }

    private long balance(TestUser user) {
        return jdbc.queryForObject("SELECT balance_paise FROM wallets WHERE id = ?", Long.class, user.walletId());
    }

    private long insertTransaction(TestUser from, TestUser to, long amountPaise, String status, String reason) {
        return jdbc.queryForObject("""
                INSERT INTO transactions (type, status, from_wallet_id, to_wallet_id, amount_paise, initiated_by,
                                          idempotency_key, request_hash, failure_reason, completed_at)
                VALUES ('TRANSFER', ?, ?, ?, ?, ?, ?, repeat('0', 64), ?, now())
                RETURNING id""", Long.class,
                status, from.walletId(), to.walletId(), amountPaise, from.id(), "naive-" + UUID.randomUUID(), reason);
    }
}
