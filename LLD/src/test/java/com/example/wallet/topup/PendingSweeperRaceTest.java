package com.example.wallet.topup;

import static com.example.wallet.TestUsers.balance;
import static com.example.wallet.TestUsers.ledgerSum;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.example.wallet.Concurrently;
import com.example.wallet.IntegrationTest;
import com.example.wallet.TestDoubles.ScriptedGateway;
import com.example.wallet.TestUsers;
import com.example.wallet.TestUsers.TestUser;
import com.example.wallet.gateway.GatewayOutcome;
import com.example.wallet.gateway.PaymentStatus;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

/**
 * The sweeper and a CAPTURED callback hit the same stuck top-up at the same moment.
 * Correct = exactly one of them wins, and the money matches the status:
 *   SUCCESS ⇔ wallet credited + one ledger entry;   FAILED ⇔ no credit, refund requested.
 */
@Import(PendingSweeperRaceTest.FreezeConfig.class)
class PendingSweeperRaceTest extends IntegrationTest {

    @Autowired TopUpService topUps;
    @Autowired PendingTimeoutSweeper sweeper;
    @Autowired ScriptedGateway gateway;
    @Autowired Freeze freeze;

    @AfterEach
    void disarm() {
        freeze.disarm();
    }

    /** Callback has flipped the row to SUCCESS but not committed. The sweeper must skip it, not wait, not fail it. */
    @Test
    void callbackInFlightSweeperSkipsTheRow() throws Exception {
        TestUser me = TestUsers.active(jdbc, 0);
        long id = stuckTopUp(me, 10_000);
        freeze.arm(Freeze.Point.AFTER_CAPTURE_CLAIMED, id);

        CompletableFuture<CallbackResult> callback = CompletableFuture.supplyAsync(
                () -> topUps.handleCallback(id, 10_000, GatewayOutcome.CAPTURED));
        assertThat(freeze.reached.await(5, TimeUnit.SECONDS)).as("callback reached the checkpoint").isTrue();

        long started = System.nanoTime();
        sweeper.sweepOnce();                                   // runs WHILE the callback holds the row
        long sweepMs = (System.nanoTime() - started) / 1_000_000;
        freeze.release();

        assertSoftly(s -> {
            s.assertThat(callback.join()).isEqualTo(CallbackResult.CREDITED);
            s.assertThat(sweepMs).as("SKIP LOCKED: sweeper didn't wait for the callback").isLessThan(1_000);
            s.assertThat(statusOf(id)).isEqualTo("SUCCESS");
            s.assertThat(balance(jdbc, me)).isEqualTo(10_000);
            s.assertThat(ledgerSum(jdbc, me)).isEqualTo(10_000);
            s.assertThat(gateway.refundsFor(id)).isZero();
        });
    }

    /** Gateway said NOT_FOUND; reconcile has claimed TIMED_OUT but not committed. A capture then arrives: it must wait, then lose. */
    @Test
    void sweeperInFlightCallbackWaitsThenTakesLateCapturePath() throws Exception {
        TestUser me = TestUsers.active(jdbc, 0);
        long id = stuckTopUp(me, 10_000);
        freeze.arm(Freeze.Point.AFTER_TIMEOUT_CLAIMED, id);

        CompletableFuture<Integer> sweep = CompletableFuture.supplyAsync(sweeper::sweepOnce);
        assertThat(freeze.reached.await(5, TimeUnit.SECONDS)).as("sweeper reached the checkpoint").isTrue();

        CompletableFuture<CallbackResult> callback = CompletableFuture.supplyAsync(
                () -> topUps.handleCallback(id, 10_000, GatewayOutcome.CAPTURED));
        Thread.sleep(300);
        boolean callbackFinishedEarly = callback.isDone();
        freeze.release();

        assertSoftly(s -> {
            s.assertThat(callbackFinishedEarly).as("callback blocked on the sweeper's row lock").isFalse();
            s.assertThat(sweep.join()).isGreaterThanOrEqualTo(1);
            s.assertThat(callback.join()).isEqualTo(CallbackResult.LATE_CAPTURE_REFUND_REQUESTED);
            s.assertThat(statusOf(id)).isEqualTo("FAILED");
            s.assertThat(balance(jdbc, me)).as("told FAILED, so never credited").isZero();
            s.assertThat(gateway.refundsFor(id)).isEqualTo(1);
        });
    }

    /** No freezing: 30 stuck top-ups, 30 callbacks and 5 sweepers all released together. */
    @Test
    void manyRacesNeverCreditAFailedTopUpOrFailACreditedOne() throws Exception {
        TestUser me = TestUsers.active(jdbc, 0);
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            ids.add(stuckTopUp(me, 1_000));
        }
        List<Callable<String>> tasks = new ArrayList<>();
        ids.forEach(id -> tasks.add(() -> topUps.handleCallback(id, 1_000, GatewayOutcome.CAPTURED).name()));
        for (int i = 0; i < 5; i++) {
            tasks.add(() -> "SWEPT " + sweeper.sweepOnce());
        }

        Concurrently.run(tasks);

        long succeeded = ids.stream().filter(id -> statusOf(id).equals("SUCCESS")).count();
        assertSoftly(s -> {
            s.assertThat(ids).allSatisfy(id -> s.assertThat(statusOf(id)).isIn("SUCCESS", "FAILED"));
            for (long id : ids) {
                long entries = jdbc.queryForObject(
                        "SELECT count(*) FROM ledger_entries WHERE transaction_id = ?", Long.class, id);
                boolean success = statusOf(id).equals("SUCCESS");
                s.assertThat(entries).as("ledger entries for %d", id).isEqualTo(success ? 1 : 0);
                s.assertThat(gateway.refundsFor(id)).as("refunds for %d", id).isEqualTo(success ? 0 : 1);
            }
            s.assertThat(balance(jdbc, me)).isEqualTo(succeeded * 1_000);
            s.assertThat(ledgerSum(jdbc, me)).isEqualTo(succeeded * 1_000);
        });
    }

    /** Gateway says CAPTURED for all: callbacks and reconcile both try to credit. Each must be credited exactly once. */
    @Test
    void callbacksAndReconcileBothCreditingNeverDoubleCredit() throws Exception {
        TestUser me = TestUsers.active(jdbc, 0);
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            long id = stuckTopUp(me, 1_000);
            gateway.statusById.put(id, new PaymentStatus(PaymentStatus.State.CAPTURED, 1_000));
            ids.add(id);
        }
        List<Callable<String>> tasks = new ArrayList<>();
        ids.forEach(id -> tasks.add(() -> topUps.handleCallback(id, 1_000, GatewayOutcome.CAPTURED).name()));
        for (int i = 0; i < 5; i++) {
            tasks.add(() -> "SWEPT " + sweeper.sweepOnce());
        }

        Concurrently.run(tasks);

        assertSoftly(s -> {
            for (long id : ids) {
                s.assertThat(statusOf(id)).as("status of %d", id).isEqualTo("SUCCESS");
                s.assertThat(jdbc.queryForObject("SELECT count(*) FROM ledger_entries WHERE transaction_id = ?",
                        Long.class, id)).as("ledger entries for %d", id).isEqualTo(1);
                s.assertThat(gateway.refundsFor(id)).isZero();
            }
            s.assertThat(balance(jdbc, me)).isEqualTo(30_000);
            s.assertThat(ledgerSum(jdbc, me)).isEqualTo(30_000);
        });
    }

    private long stuckTopUp(TestUser user, long amountPaise) {
        long id = topUps.start(user.id(), amountPaise, UUID.randomUUID().toString()).response().transactionId();
        jdbc.update("UPDATE transactions SET created_at = now() - interval '2 minutes' WHERE id = ?", id);
        return id;
    }

    private String statusOf(long id) {
        return jdbc.queryForObject("SELECT status FROM transactions WHERE id = ?", String.class, id);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class FreezeConfig {
        @Bean
        Freeze freeze() {
            return new Freeze();
        }
    }

    /** Freezes ONE actor at an armed point for one target row until the test releases it. */
    static final class Freeze implements PendingTestHook {

        enum Point { NONE, AFTER_CAPTURE_CLAIMED, AFTER_TIMEOUT_CLAIMED }

        private volatile Point armed = Point.NONE;
        private volatile long target;
        volatile CountDownLatch reached = new CountDownLatch(1);
        private volatile CountDownLatch release = new CountDownLatch(1);

        void arm(Point point, long transactionId) {
            reached = new CountDownLatch(1);
            release = new CountDownLatch(1);
            target = transactionId;
            armed = point;
        }

        void release() {
            release.countDown();
        }

        void disarm() {
            armed = Point.NONE;
            release.countDown();
        }

        @Override
        public void afterCaptureClaimed(long transactionId) {
            if (armed == Point.AFTER_CAPTURE_CLAIMED && transactionId == target) {
                hold();
            }
        }

        @Override
        public void afterTimeoutClaimed(long transactionId) {
            if (armed == Point.AFTER_TIMEOUT_CLAIMED && transactionId == target) {
                hold();
            }
        }

        private void hold() {
            armed = Point.NONE;   // freeze only the first actor that gets here
            reached.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
