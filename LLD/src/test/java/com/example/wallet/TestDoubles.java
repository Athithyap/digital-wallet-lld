package com.example.wallet;

import com.example.testsupport.BoomController;
import com.example.wallet.gateway.GatewayUnavailableException;
import com.example.wallet.gateway.PaymentGateway;
import com.example.wallet.gateway.PaymentStatus;
import com.example.wallet.notification.Notifier;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * Test doubles for EVERY integration test (imported by IntegrationTest), so all test classes keep
 * sharing one Spring context and one Postgres container. Tests filter recorded calls by their own
 * ids, because other tests write to the same doubles.
 */
@TestConfiguration(proxyBeanMethods = false)
public class TestDoubles {

    @Bean
    @Primary
    public ScriptedGateway scriptedGateway() {
        return new ScriptedGateway();
    }

    @Bean
    @Primary
    public RecordingNotifier recordingNotifier() {
        return new RecordingNotifier();
    }

    @Bean
    BoomController boomController() {
        return new BoomController();
    }

    /**
     * Never calls back on its own: tests call TopUpService.handleCallback at the exact moment they want.
     * status() answers whatever the test scripted in {@code statusById}; unscripted ids say NOT_FOUND
     * ("the charge never reached us"), so a stuck top-up times out unless a test says otherwise.
     */
    public static class ScriptedGateway implements PaymentGateway {

        public record Call(long transactionId, long amountPaise) {
        }

        public final List<Call> charges = new CopyOnWriteArrayList<>();
        public final List<Call> refunds = new CopyOnWriteArrayList<>();
        public final Set<Long> unavailableForAmount = ConcurrentHashMap.newKeySet();
        public final Map<Long, PaymentStatus> statusById = new ConcurrentHashMap<>();
        public final Set<Long> statusUnreachable = ConcurrentHashMap.newKeySet();
        public final List<Long> statusCalls = new CopyOnWriteArrayList<>();
        /** Refund calls for these ids throw (simulated timeout) this many more times. */
        public final Map<Long, Integer> refundFailuresLeft = new ConcurrentHashMap<>();

        @Override
        public void charge(long transactionId, long amountPaise) {
            if (unavailableForAmount.contains(amountPaise)) {
                throw new GatewayUnavailableException("scripted: connection refused");
            }
            charges.add(new Call(transactionId, amountPaise));
        }

        @Override
        public void refund(long transactionId, long amountPaise) {
            refunds.add(new Call(transactionId, amountPaise));   // every call, including failed ones
            boolean[] fail = {false};
            refundFailuresLeft.computeIfPresent(transactionId, (k, left) -> {
                fail[0] = true;
                return left > 1 ? left - 1 : null;   // null removes the entry: no more failures
            });
            if (fail[0]) {
                throw new GatewayUnavailableException("scripted: refund timed out");
            }
        }

        @Override
        public PaymentStatus status(long transactionId) {
            statusCalls.add(transactionId);
            if (statusUnreachable.contains(transactionId)) {
                throw new GatewayUnavailableException("scripted: status timed out");
            }
            return statusById.getOrDefault(transactionId, PaymentStatus.notFound());
        }

        public long chargesFor(long transactionId) {
            return charges.stream().filter(c -> c.transactionId() == transactionId).count();
        }

        public long refundsFor(long transactionId) {
            return refunds.stream().filter(c -> c.transactionId() == transactionId).count();
        }
    }

    public static class RecordingNotifier implements Notifier {

        public record Sent(long userId, String message, long threadId) {
        }

        public final List<Sent> sent = new CopyOnWriteArrayList<>();
        public final Set<Long> failFor = ConcurrentHashMap.newKeySet();

        @Override
        public void send(long userId, String message) {
            if (failFor.contains(userId)) {
                throw new IllegalStateException("push provider down");
            }
            sent.add(new Sent(userId, message, Thread.currentThread().threadId()));
        }

        public List<Sent> to(long userId) {
            return sent.stream().filter(s -> s.userId() == userId).toList();
        }
    }

    /** Polls until true or the timeout passes. For async work; no extra library needed. */
    public static boolean eventually(Duration timeout, BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(20);
        }
        return condition.getAsBoolean();
    }
}
