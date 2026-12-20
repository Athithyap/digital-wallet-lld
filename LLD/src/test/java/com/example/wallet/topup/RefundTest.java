package com.example.wallet.topup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.example.wallet.Concurrently;
import com.example.wallet.IntegrationTest;
import com.example.wallet.TestDoubles.ScriptedGateway;
import com.example.wallet.TestUsers;
import com.example.wallet.TestUsers.TestUser;
import com.example.wallet.config.RefundProperties;
import com.example.wallet.gateway.GatewayOutcome;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The user was told FAILED but the gateway kept their money. The refund must happen even if the gateway
 * call fails or the app crashes after commit, and must never be sent more often than needed.
 */
class RefundTest extends IntegrationTest {

    @Autowired TopUpService topUps;
    @Autowired RefundService refunds;
    @Autowired PendingTimeoutSweeper sweeper;
    @Autowired ScriptedGateway gateway;
    @Autowired TransactionTemplate tx;
    @Autowired RefundProperties props;

    TestUser me;

    @BeforeEach
    void setUp() {
        me = TestUsers.active(jdbc, 0);
    }

    @Test
    void lateCaptureRecordsTheRefundAndPaysItOnce() {
        long id = timedOut(10_000);

        CallbackResult result = topUps.handleCallback(id, 10_000, GatewayOutcome.CAPTURED);

        assertSoftly(s -> {
            s.assertThat(result).isEqualTo(CallbackResult.LATE_CAPTURE_REFUND_REQUESTED);
            s.assertThat(refundStatus(id)).isEqualTo("DONE");
            s.assertThat(attempts(id)).isEqualTo(1);
            s.assertThat(gateway.refundsFor(id)).isEqualTo(1);
            s.assertThat(topUps.get(me.id(), id).refundStatus()).as("the user can see it").isEqualTo("DONE");
        });
    }

    /** Before step 9 every duplicate late callback called gateway.refund() again. */
    @Test
    void duplicateLateCaptureCallbackDoesNotRefundAgain() {
        long id = timedOut(10_000);
        topUps.handleCallback(id, 10_000, GatewayOutcome.CAPTURED);

        CallbackResult second = topUps.handleCallback(id, 10_000, GatewayOutcome.CAPTURED);

        assertSoftly(s -> {
            s.assertThat(second).isEqualTo(CallbackResult.ALREADY_FINISHED);
            s.assertThat(gateway.refundsFor(id)).isEqualTo(1);
        });
    }

    @Test
    void gatewayFailsOnTheFastPathThenTheRetrierPaysAfterBackoff() {
        long id = timedOut(10_000);
        gateway.refundFailuresLeft.put(id, 1);

        topUps.handleCallback(id, 10_000, GatewayOutcome.CAPTURED);

        assertSoftly(s -> {
            s.assertThat(refundStatus(id)).as("owed, still on disk").isEqualTo("PENDING");
            s.assertThat(attempts(id)).isEqualTo(1);
            s.assertThat(nextAttemptAt(id)).as("backed off").isAfter(Instant.now());
        });

        refunds.retryDueOnce();
        assertThat(gateway.refundsFor(id)).as("not due yet: no call").isEqualTo(1);

        makeDue(id);
        refunds.retryDueOnce();
        assertSoftly(s -> {
            s.assertThat(refundStatus(id)).isEqualTo("DONE");
            s.assertThat(attempts(id)).isEqualTo(2);
            s.assertThat(gateway.refundsFor(id)).isEqualTo(2);
        });
    }

    /**
     * The step-8 gap: crash after committing FAILED, before calling the gateway. We recreate exactly what
     * such a crash leaves on disk (refund requested in the FAILED transaction, never attempted).
     */
    @Test
    void crashAfterCommitBeforeTheGatewayCallIsPaidByTheRetrier() {
        long id = timedOut(10_000);
        tx.executeWithoutResult(s -> assertThat(refunds.requestInCurrentTx(id, Instant.now())).isTrue());
        assertThat(gateway.refundsFor(id)).isZero();

        refunds.retryDueOnce();

        assertSoftly(s -> {
            s.assertThat(refundStatus(id)).isEqualTo("DONE");
            s.assertThat(gateway.refundsFor(id)).isEqualTo(1);
        });
    }

    /** Crash DURING the gateway call: the row was claimed (lease) but no outcome recorded. */
    @Test
    void crashMidCallIsRetriedOnlyAfterTheLeaseExpires() {
        long id = timedOut(10_000);
        tx.executeWithoutResult(s -> refunds.requestInCurrentTx(id, Instant.now()));
        jdbc.update("""
                UPDATE transactions SET refund_attempts = 1, refund_next_attempt_at = now() + interval '30 seconds'
                 WHERE id = ?""", id);

        refunds.retryDueOnce();
        assertThat(gateway.refundsFor(id)).as("lease still held by the 'crashed' worker").isZero();

        makeDue(id);
        refunds.retryDueOnce();
        assertSoftly(s -> {
            s.assertThat(refundStatus(id)).isEqualTo("DONE");
            s.assertThat(attempts(id)).isEqualTo(2);
        });
    }

    @Test
    void givesUpToManualAfterMaxAttemptsAndStopsCalling() {
        long id = timedOut(10_000);
        tx.executeWithoutResult(s -> refunds.requestInCurrentTx(id, Instant.now()));
        jdbc.update("UPDATE transactions SET refund_attempts = ? WHERE id = ?", props.maxAttempts() - 1, id);
        gateway.refundFailuresLeft.put(id, 1);

        refunds.retryDueOnce();
        assertThat(refundStatus(id)).isEqualTo("MANUAL");

        makeDue(id);
        refunds.retryDueOnce();
        assertSoftly(s -> {
            s.assertThat(refundStatus(id)).isEqualTo("MANUAL");
            s.assertThat(gateway.refundsFor(id)).as("no calls after giving up").isEqualTo(1);
            s.assertThat(topUps.get(me.id(), id).refundStatus()).isEqualTo("MANUAL");
        });
    }

    @Test
    void manyWorkersPayEachRefundExactlyOnce() throws Exception {
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            long id = timedOut(1_000);
            tx.executeWithoutResult(s -> refunds.requestInCurrentTx(id, Instant.now()));
            ids.add(id);
        }
        List<Callable<String>> workers = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            workers.add(() -> "refunded " + refunds.retryDueOnce());
        }

        Concurrently.run(workers);

        assertSoftly(s -> {
            for (long id : ids) {
                s.assertThat(refundStatus(id)).as("status of %d", id).isEqualTo("DONE");
                s.assertThat(gateway.refundsFor(id)).as("gateway calls for %d", id).isEqualTo(1);
            }
        });
    }

    @Test
    void requestingOutsideTheFailingTransactionIsRefused() {
        long id = timedOut(10_000);

        assertThatThrownBy(() -> refunds.requestInCurrentTx(id, Instant.now()))
                .isInstanceOf(IllegalStateException.class);
        assertThat(refundStatus(id)).isNull();
    }

    @Test
    void databaseRefusesARefundOnASuccessfulTopUp() {
        long id = topUps.start(me.id(), 10_000, UUID.randomUUID().toString()).response().transactionId();
        topUps.handleCallback(id, 10_000, GatewayOutcome.CAPTURED);

        tx.executeWithoutResult(s -> assertThat(refunds.requestInCurrentTx(id, Instant.now())).isFalse());
        assertThatThrownBy(() -> jdbc.update("""
                UPDATE transactions SET refund_status = 'PENDING', refund_requested_at = now() WHERE id = ?""", id))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    // ---------- helpers ----------

    /** A top-up the gateway never confirmed in time: FAILED (TIMED_OUT), no refund owed yet. */
    private long timedOut(long amountPaise) {
        long id = topUps.start(me.id(), amountPaise, UUID.randomUUID().toString()).response().transactionId();
        jdbc.update("UPDATE transactions SET created_at = now() - interval '2 minutes' WHERE id = ?", id);
        assertThat(topUps.reconcile(id)).isEqualTo(ReconcileResult.TIMED_OUT);
        return id;
    }

    private void makeDue(long id) {
        jdbc.update("UPDATE transactions SET refund_next_attempt_at = now() - interval '1 second' WHERE id = ?", id);
    }

    private String refundStatus(long id) {
        return jdbc.queryForObject("SELECT refund_status FROM transactions WHERE id = ?", String.class, id);
    }

    private int attempts(long id) {
        return jdbc.queryForObject("SELECT refund_attempts FROM transactions WHERE id = ?", Integer.class, id);
    }

    private Instant nextAttemptAt(long id) {
        return jdbc.queryForObject("SELECT refund_next_attempt_at FROM transactions WHERE id = ?",
                java.time.OffsetDateTime.class, id).toInstant();
    }
}
