package com.example.wallet.topup;

import static com.example.wallet.TestUsers.balance;
import static com.example.wallet.TestUsers.ledgerSum;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.example.wallet.IntegrationTest;
import com.example.wallet.TestDoubles.ScriptedGateway;
import com.example.wallet.TestUsers;
import com.example.wallet.TestUsers.TestUser;
import com.example.wallet.gateway.GatewayOutcome;
import com.example.wallet.gateway.PaymentStatus;
import com.example.wallet.gateway.PaymentStatus.State;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * A top-up got no usable callback within 60s. Reconciliation asks the gateway and must make the
 * money match the status in every case: never "FAILED" while the user's money is gone and unrefunded.
 */
class ReconcileTest extends IntegrationTest {

    @Autowired TopUpService topUps;
    @Autowired PendingTimeoutSweeper sweeper;
    @Autowired ScriptedGateway gateway;

    TestUser me;

    @BeforeEach
    void setUp() {
        me = TestUsers.active(jdbc, 1_000);
    }

    @AfterEach
    void cleanUp() {
        gateway.statusUnreachable.clear();   // shared double: an unreachable row would stop other tests' sweeps
        // The overflow test forces a balance with no ledger entry. Put back what the ledger says, so the
        // database-wide "balance == SUM(ledger)" check in SeedDataTest still holds.
        jdbc.update("""
                UPDATE wallets w SET balance_paise = (SELECT COALESCE(SUM(l.amount_paise), 0)
                                                        FROM ledger_entries l WHERE l.wallet_id = w.id)
                 WHERE w.user_id = ?""", me.id());
    }

    @Test
    void lostCallbackButGatewayCapturedCreditsTheWallet() {
        long id = stale(50_000);
        gateway.statusById.put(id, new PaymentStatus(State.CAPTURED, 50_000));

        assertThat(topUps.reconcile(id)).isEqualTo(ReconcileResult.CREDITED);

        assertSoftly(s -> {
            s.assertThat(statusOf(id)).isEqualTo("SUCCESS");
            s.assertThat(balance(jdbc, me)).isEqualTo(51_000);
            s.assertThat(ledgerSum(jdbc, me)).isEqualTo(51_000);
            s.assertThat(gateway.refundsFor(id)).isZero();
        });
    }

    @Test
    void gatewayDeclinedMarksFailedDeclined() {
        long id = stale(50_000);
        gateway.statusById.put(id, new PaymentStatus(State.DECLINED, 50_000));

        assertThat(topUps.reconcile(id)).isEqualTo(ReconcileResult.DECLINED);

        assertSoftly(s -> {
            s.assertThat(statusOf(id)).isEqualTo("FAILED");
            s.assertThat(reasonOf(id)).isEqualTo("DECLINED");
            s.assertThat(balance(jdbc, me)).isEqualTo(1_000);
        });
    }

    @Test
    void gatewayNeverGotTheChargeMarksTimedOut() {
        long id = stale(50_000);   // unscripted → NOT_FOUND

        assertThat(topUps.reconcile(id)).isEqualTo(ReconcileResult.TIMED_OUT);

        assertSoftly(s -> {
            s.assertThat(statusOf(id)).isEqualTo("FAILED");
            s.assertThat(reasonOf(id)).isEqualTo("TIMED_OUT");
            s.assertThat(gateway.refundsFor(id)).as("nothing was taken, nothing to refund").isZero();
        });
    }

    @Test
    void gatewayStillProcessingLeavesItPendingEvenPast60s() {
        long id = stale(50_000);
        gateway.statusById.put(id, new PaymentStatus(State.PROCESSING, 50_000));

        assertThat(topUps.reconcile(id)).isEqualTo(ReconcileResult.STILL_PENDING);
        assertThat(statusOf(id)).as("failing it now could strand a later capture").isEqualTo("PENDING");

        // The gateway decides later: the next sweep picks it up.
        gateway.statusById.put(id, new PaymentStatus(State.CAPTURED, 50_000));
        sweeper.sweepOnce();
        assertSoftly(s -> {
            s.assertThat(statusOf(id)).isEqualTo("SUCCESS");
            s.assertThat(balance(jdbc, me)).isEqualTo(51_000);
        });
    }

    @Test
    void gatewayAmountDiffersLeavesItPendingForAHuman() {
        long id = stale(50_000);
        gateway.statusById.put(id, new PaymentStatus(State.CAPTURED, 99_999));

        assertThat(topUps.reconcile(id)).isEqualTo(ReconcileResult.NEEDS_REVIEW);

        assertSoftly(s -> {
            s.assertThat(statusOf(id)).isEqualTo("PENDING");
            s.assertThat(balance(jdbc, me)).isEqualTo(1_000);
        });
        gateway.statusById.put(id, new PaymentStatus(State.DECLINED, 50_000));   // don't leave it for other tests
        topUps.reconcile(id);
    }

    @Test
    void gatewayUnreachableLeavesRowsPendingAndStopsTheRound() {
        long first = stale(50_000);
        long second = stale(50_000);
        backdate(first, 86_400 * 30);   // oldest rows in the DB, so this sweep reaches them first, in this order
        backdate(second, 86_400 * 30 - 1);
        gateway.statusUnreachable.add(first);

        sweeper.sweepOnce();

        assertSoftly(s -> {
            s.assertThat(statusOf(first)).isEqualTo("PENDING");
            s.assertThat(statusOf(second)).isEqualTo("PENDING");
            s.assertThat(gateway.statusCalls).as("stopped after the gateway failed").doesNotContain(second);
        });

        gateway.statusUnreachable.clear();
        sweeper.sweepOnce();   // gateway back: both are resolved (NOT_FOUND → TIMED_OUT)
        assertSoftly(s -> {
            s.assertThat(reasonOf(first)).isEqualTo("TIMED_OUT");
            s.assertThat(reasonOf(second)).isEqualTo("TIMED_OUT");
        });
    }

    /**
     * The step-7 bug, reproduced: the gateway captured, our credit crashes (balance overflow), so the
     * callback fails and the row stays PENDING. Before reconciliation the sweeper then marked it
     * TIMED_OUT and nobody refunded the user. Now: FAILED (CREDIT_FAILED) and refunded, exactly once.
     */
    @Test
    void capturedButCreditKeepsCrashingIsRefundedNotStranded() {
        long nearMax = Long.MAX_VALUE - 10;
        jdbc.update("UPDATE wallets SET balance_paise = ? WHERE user_id = ?", nearMax, me.id());
        long id = stale(50_000);
        gateway.statusById.put(id, new PaymentStatus(State.CAPTURED, 50_000));

        assertThatThrownBy(() -> topUps.handleCallback(id, 50_000, GatewayOutcome.CAPTURED))
                .isInstanceOf(ArithmeticException.class);
        assertThat(statusOf(id)).as("the crashed callback rolled back").isEqualTo("PENDING");

        assertThat(topUps.reconcile(id)).isEqualTo(ReconcileResult.CREDIT_FAILED_REFUND_REQUESTED);
        assertThat(topUps.reconcile(id)).as("second run changes nothing").isEqualTo(ReconcileResult.ALREADY_FINISHED);

        assertSoftly(s -> {
            s.assertThat(statusOf(id)).isEqualTo("FAILED");
            s.assertThat(reasonOf(id)).isEqualTo("CREDIT_FAILED");
            s.assertThat(jdbc.queryForObject("SELECT refund_status FROM transactions WHERE id = ?", String.class, id))
                    .as("refund recorded and confirmed").isEqualTo("DONE");
            s.assertThat(balance(jdbc, me)).as("never credited").isEqualTo(nearMax);
            s.assertThat(gateway.refundsFor(id)).isEqualTo(1);
        });
    }

    @Test
    void lateCallbackAfterReconcileCreditedDoesNothing() {
        long id = stale(50_000);
        gateway.statusById.put(id, new PaymentStatus(State.CAPTURED, 50_000));
        topUps.reconcile(id);

        assertSoftly(s -> {
            s.assertThat(topUps.handleCallback(id, 50_000, GatewayOutcome.CAPTURED)).isEqualTo(CallbackResult.ALREADY_FINISHED);
            s.assertThat(balance(jdbc, me)).as("credited once").isEqualTo(51_000);
            s.assertThat(gateway.refundsFor(id)).isZero();
        });
    }

    @Test
    void finishedTopUpIsNotSentToTheGatewayAgain() {
        long id = stale(50_000);
        topUps.handleCallback(id, 50_000, GatewayOutcome.DECLINED);

        assertThat(topUps.reconcile(id)).isEqualTo(ReconcileResult.ALREADY_FINISHED);
        assertThat(gateway.statusCalls).doesNotContain(id);
    }

    // ---------- helpers ----------

    private long stale(long amountPaise) {
        long id = topUps.start(me.id(), amountPaise, UUID.randomUUID().toString()).response().transactionId();
        backdate(id, 120);
        return id;
    }

    private void backdate(long id, int seconds) {
        jdbc.update("UPDATE transactions SET created_at = now() - make_interval(secs => ?) WHERE id = ?", seconds, id);
    }

    private String statusOf(long id) {
        return jdbc.queryForObject("SELECT status FROM transactions WHERE id = ?", String.class, id);
    }

    private String reasonOf(long id) {
        return jdbc.queryForObject("SELECT failure_reason FROM transactions WHERE id = ?", String.class, id);
    }
}
