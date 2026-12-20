package com.example.wallet.transfer;

import static com.example.wallet.TestUsers.balance;
import static com.example.wallet.TestUsers.ledgerSum;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.wallet.Concurrently;
import com.example.wallet.IntegrationTest;
import com.example.wallet.TestUsers;
import com.example.wallet.TestUsers.TestUser;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Deterministic interleavings against the REAL (locked) TransferService. Each test arms a
 * checkpoint that tries to hold two requests at a dangerous point. With correct locking the
 * second request can never reach that point while the first is there: it's waiting on the row
 * lock. So the checkpoint gives up after HOLD_MS and the first request carries on.
 * (HOLD_MS must stay below lock-timeout, or the waiting request would time out instead.)
 */
@Import(TransferRaceTest.CheckpointConfig.class)
@TestPropertySource(properties = "wallet.transfer.lock-timeout=1s")
class TransferRaceTest extends IntegrationTest {

    static final long HOLD_MS = 300;

    @Autowired
    TransferService transfers;

    @Autowired
    Checkpoints checkpoints;

    @Autowired
    TransactionTemplate tx;

    @AfterEach
    void disarm() {
        checkpoints.disarm();
    }

    @Test
    void twoSendsAtTheSameMomentCannotBothPassTheBalanceCheck() throws Exception {
        TestUser asha = TestUsers.active(jdbc, 10_000);   // ₹100
        TestUser ravi = TestUsers.active(jdbc, 0);
        checkpoints.arm(Checkpoints.Point.AFTER_CHECK);

        List<String> outcomes = Concurrently.run(2,
                () -> transfers.send(asha.id(), ravi.phone(), 8_000, UUID.randomUUID().toString()).response().status());

        long ashaBalance = balance(jdbc, asha);
        long raviBalance = balance(jdbc, ravi);
        assertSoftly(s -> {
            s.assertThat(outcomes).as("exactly one ₹80 send fits in ₹100").containsExactlyInAnyOrder("SUCCESS", "FAILED");
            s.assertThat(ashaBalance).as("Asha's balance").isEqualTo(2_000);
            s.assertThat(raviBalance).as("Ravi's balance").isEqualTo(8_000);
            s.assertThat(ledgerSum(jdbc, asha)).as("Asha's ledger").isEqualTo(ashaBalance);
            s.assertThat(ledgerSum(jdbc, ravi)).as("Ravi's ledger").isEqualTo(raviBalance);
        });
    }

    /**
     * The exact interleaving that deadlocks the naive code (see NaiveTransferProofTest): each
     * request tries to pause while holding ONE lock. With lowest-id-first ordering, both
     * requests want the SAME first lock, so the second waits before holding anything and the
     * circular wait can't form.
     */
    @Test
    void oppositeTransfersAtTheSameMomentCannotDeadlock() throws Exception {
        TestUser a = TestUsers.active(jdbc, 10_000);
        TestUser b = TestUsers.active(jdbc, 10_000);
        checkpoints.arm(Checkpoints.Point.AFTER_FIRST_LOCK);

        List<Callable<String>> tasks = List.of(
                () -> transfers.send(a.id(), b.phone(), 1_000, UUID.randomUUID().toString()).response().status(),
                () -> transfers.send(b.id(), a.phone(), 2_500, UUID.randomUUID().toString()).response().status());
        List<String> outcomes = Concurrently.run(tasks);

        long aBalance = balance(jdbc, a);
        long bBalance = balance(jdbc, b);
        assertSoftly(s -> {
            s.assertThat(outcomes).as("both succeed: no deadlock victim, no lock timeout")
                    .containsExactly("SUCCESS", "SUCCESS");
            s.assertThat(aBalance).as("A: -10 +25").isEqualTo(11_500);
            s.assertThat(bBalance).as("B: +10 -25").isEqualTo(8_500);
            s.assertThat(ledgerSum(jdbc, a)).as("A's ledger").isEqualTo(aBalance);
            s.assertThat(ledgerSum(jdbc, b)).as("B's ledger").isEqualTo(bBalance);
        });
    }

    /**
     * Guard (step 7). The claim INSERT's foreign-key checks take FOR KEY SHARE on BOTH wallets.
     * If two transfers both get past the INSERT before either locks, a plain FOR UPDATE on the
     * lower wallet would wait for the other's key-share lock: deadlock, despite id ordering
     * (reproduced by hand in psql). It doesn't happen because Hibernate's PESSIMISTIC_WRITE on
     * Postgres emits FOR NO KEY UPDATE, which doesn't conflict with FOR KEY SHARE. This test fails
     * if anyone replaces lockById with a native "FOR UPDATE".
     */
    @Test
    void transfersBothPastTheKeyClaimDoNotDeadlockOnForeignKeyLocks() throws Exception {
        TestUser a = TestUsers.active(jdbc, 10_000);
        TestUser b = TestUsers.active(jdbc, 10_000);
        checkpoints.arm(Checkpoints.Point.AFTER_KEY_CLAIMED);

        List<Callable<String>> tasks = List.of(
                () -> transfers.send(a.id(), b.phone(), 1_000, UUID.randomUUID().toString()).response().status(),
                () -> transfers.send(b.id(), a.phone(), 2_500, UUID.randomUUID().toString()).response().status());
        List<String> outcomes = Concurrently.run(tasks);

        assertSoftly(s -> {
            s.assertThat(outcomes).as("no deadlock victim, no lock timeout").containsExactly("SUCCESS", "SUCCESS");
            s.assertThat(balance(jdbc, a)).isEqualTo(11_500);
            s.assertThat(balance(jdbc, b)).isEqualTo(8_500);
        });
    }

    /**
     * Forces the exact-same-moment case down the ON CONFLICT path: the first request claims the
     * key and pauses BEFORE committing. The twin's INSERT can't finish until the first commits,
     * so it never reaches the checkpoint. Afterwards it finds the committed row and replays it.
     */
    @Test
    void identicalTwinWaitsOnTheKeyThenReplaysTheWinner() throws Exception {
        TestUser me = TestUsers.active(jdbc, 10_000);
        TestUser other = TestUsers.active(jdbc, 0);
        String key = UUID.randomUUID().toString();
        checkpoints.arm(Checkpoints.Point.AFTER_KEY_CLAIMED);

        List<String> outcomes = Concurrently.run(2, () -> {
            TransferResult r = transfers.send(me.id(), other.phone(), 1_000, key);
            return r.response().status() + (r.replayed() ? " replayed" : " original");
        });

        assertSoftly(s -> {
            s.assertThat(outcomes).containsExactlyInAnyOrder("SUCCESS original", "SUCCESS replayed");
            s.assertThat(balance(jdbc, me)).isEqualTo(9_000);
            s.assertThat(balance(jdbc, other)).isEqualTo(1_000);
        });
    }

    @Test
    void waitingTooLongForALockReturns503AndMovesNothing() throws Exception {
        TestUser me = TestUsers.active(jdbc, 10_000);
        TestUser other = TestUsers.active(jdbc, 0);
        String token = login(me.phone(), me.pin());

        // Another transaction grabs my wallet row and sits on it for longer than lock-timeout (1s).
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = Thread.ofVirtual().start(() -> tx.executeWithoutResult(s -> {
            jdbc.queryForObject("SELECT id FROM wallets WHERE id = ? FOR UPDATE", Long.class, me.walletId());
            locked.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }));
        locked.await();

        try {
            mockMvc.perform(post("/api/me/transfers")
                            .header(HttpHeaders.AUTHORIZATION, bearer(token))
                            .header("Idempotency-Key", UUID.randomUUID().toString())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"toPhone\":\"" + other.phone() + "\",\"amountPaise\":500}"))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("TRY_AGAIN"))
                    .andExpect(header().string(HttpHeaders.RETRY_AFTER, "1"));
        } finally {
            release.countDown();
            holder.join();
        }

        assertSoftly(s -> {
            s.assertThat(balance(jdbc, me)).isEqualTo(10_000);
            s.assertThat(balance(jdbc, other)).isZero();
            s.assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM transactions WHERE from_wallet_id = ?", Long.class, me.walletId()))
                    .as("nothing recorded; the client can retry with the same key").isZero();
        });
    }

    /**
     * Found on the first real run (step 7). An identical request still in flight holds the key;
     * the twin's INSERT … ON CONFLICT waits for it (JdbcTemplate, not JPA). On lock timeout the
     * client must get 503 TRY_AGAIN, not 500.
     */
    @Test
    void twinStuckWaitingOnTheKeyGets503NotInternalError() throws Exception {
        TestUser me = TestUsers.active(jdbc, 10_000);
        TestUser other = TestUsers.active(jdbc, 0);
        String token = login(me.phone(), me.pin());
        String key = UUID.randomUUID().toString();

        // Another "request" has claimed this key and hasn't committed yet.
        CountDownLatch claimed = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = Thread.ofVirtual().start(() -> tx.executeWithoutResult(s -> {
            jdbc.update("""
                    INSERT INTO transactions (type, status, from_wallet_id, to_wallet_id, amount_paise,
                                              initiated_by, idempotency_key, request_hash)
                    VALUES ('TRANSFER', 'PENDING', ?, ?, 500, ?, ?, repeat('0', 64))""",
                    me.walletId(), other.walletId(), me.id(), key);
            claimed.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            s.setRollbackOnly();
        }));
        claimed.await();

        try {
            mockMvc.perform(post("/api/me/transfers")
                            .header(HttpHeaders.AUTHORIZATION, bearer(token))
                            .header("Idempotency-Key", key)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"toPhone\":\"" + other.phone() + "\",\"amountPaise\":500}"))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.code").value("TRY_AGAIN"));
        } finally {
            release.countDown();
            holder.join();
        }
    }

    /** Holds up to two requests at one armed point, for at most HOLD_MS. */
    static final class Checkpoints implements TransferTestHook {

        enum Point { NONE, AFTER_KEY_CLAIMED, AFTER_FIRST_LOCK, AFTER_CHECK }

        private volatile Point armed = Point.NONE;
        private volatile CyclicBarrier barrier = new CyclicBarrier(2);

        void arm(Point point) {
            barrier = new CyclicBarrier(2);
            armed = point;
        }

        void disarm() {
            armed = Point.NONE;
        }

        @Override
        public void afterKeyClaimed() {
            if (armed == Point.AFTER_KEY_CLAIMED) {
                hold();
            }
        }

        @Override
        public void afterFirstLock() {
            if (armed == Point.AFTER_FIRST_LOCK) {
                hold();
            }
        }

        @Override
        public void betweenCheckAndWrite() {
            if (armed == Point.AFTER_CHECK) {
                hold();
            }
        }

        private void hold() {
            try {
                barrier.await(HOLD_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (BrokenBarrierException | TimeoutException e) {
                // The other request never got here: it is waiting on our lock. That's the point.
            }
        }
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class CheckpointConfig {
        @Bean
        Checkpoints checkpoints() {
            return new Checkpoints();
        }
    }
}
