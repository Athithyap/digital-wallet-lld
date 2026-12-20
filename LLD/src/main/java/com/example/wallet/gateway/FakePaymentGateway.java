package com.example.wallet.gateway;

import com.example.wallet.config.FakeGatewayProperties;
import com.example.wallet.gateway.PaymentStatus.State;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Simulated gateway. For each charge it rolls a die (rates from wallet.gateway.fake.*):
 * <ul>
 *   <li>capture: PROCESSING for a random delay, then CAPTURED and a callback</li>
 *   <li>decline: PROCESSING for a random delay, then DECLINED and a callback</li>
 *   <li>unreachable: throws GatewayUnavailableException right away; it never recorded the charge</li>
 *   <li>anything left: CAPTURED after the delay but the callback is LOST (the user paid, we were never
 *       told). Only reconciliation can find these.</li>
 * </ul>
 * Like a real gateway it remembers every payment, so status() tells the truth. status() is itself
 * unreachable at the same unreachable-rate, so reconciliation also has to cope with "don't know yet";
 * so is refund(), so refunds have to be retried.
 *
 * Callbacks run on their own virtual thread, like an HTTP call arriving from outside.
 * The map is never pruned: fine for a simulation, a real gateway keeps this history for us.
 * Tests replace this bean with a scripted one so they control exactly when callbacks happen.
 */
@Component
class FakePaymentGateway implements PaymentGateway {

    private static final Logger log = LoggerFactory.getLogger(FakePaymentGateway.class);

    private final FakeGatewayProperties props;
    private final ObjectProvider<GatewayCallbacks> callbacks;   // lazy: TopUpService depends on us
    private final Map<Long, PaymentStatus> payments = new ConcurrentHashMap<>();
    private final Set<Long> refunded = ConcurrentHashMap.newKeySet();

    FakePaymentGateway(FakeGatewayProperties props, ObjectProvider<GatewayCallbacks> callbacks) {
        this.props = props;
        this.callbacks = callbacks;
    }

    @Override
    public void charge(long transactionId, long amountPaise) {
        double roll = ThreadLocalRandom.current().nextDouble();
        double captureUpTo = props.captureRate();
        double declineUpTo = captureUpTo + props.declineRate();
        double unreachableUpTo = declineUpTo + props.unreachableRate();

        if (roll >= declineUpTo && roll < unreachableUpTo) {
            throw new GatewayUnavailableException("Fake gateway: connection refused");
        }
        // Same order id twice = same payment, like a real gateway's dedupe.
        if (payments.putIfAbsent(transactionId, new PaymentStatus(State.PROCESSING, amountPaise)) != null) {
            return;
        }
        if (roll < captureUpTo) {
            decideLater(transactionId, amountPaise, State.CAPTURED, true);
        } else if (roll < declineUpTo) {
            decideLater(transactionId, amountPaise, State.DECLINED, true);
        } else {
            decideLater(transactionId, amountPaise, State.CAPTURED, false);
        }
    }

    /** Idempotent by transactionId, like a real refund API with an idempotency key. Unreachable at unreachable-rate. */
    @Override
    public void refund(long transactionId, long amountPaise) {
        if (ThreadLocalRandom.current().nextDouble() < props.unreachableRate()) {
            throw new GatewayUnavailableException("Fake gateway: refund timed out");
        }
        if (!refunded.add(transactionId)) {
            log.info("FAKE-GATEWAY refund transactionId={} already done; no-op", transactionId);
            return;
        }
        log.info("FAKE-GATEWAY refund transactionId={} amountPaise={}", transactionId, amountPaise);
    }

    @Override
    public PaymentStatus status(long transactionId) {
        if (ThreadLocalRandom.current().nextDouble() < props.unreachableRate()) {
            throw new GatewayUnavailableException("Fake gateway: status timed out");
        }
        return payments.getOrDefault(transactionId, PaymentStatus.notFound());
    }

    private void decideLater(long transactionId, long amountPaise, State outcome, boolean callBack) {
        Duration delay = randomDelay();
        Thread.ofVirtual().name("fake-gateway-" + transactionId).start(() -> {
            try {
                Thread.sleep(delay);
                payments.put(transactionId, new PaymentStatus(outcome, amountPaise));
                if (!callBack) {
                    log.info("FAKE-GATEWAY transactionId={} {}; callback lost", transactionId, outcome);
                    return;
                }
                GatewayOutcome result = outcome == State.CAPTURED ? GatewayOutcome.CAPTURED : GatewayOutcome.DECLINED;
                callbacks.getObject().onPaymentResult(transactionId, amountPaise, result);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (RuntimeException e) {
                // A real gateway would retry the webhook later; the fake gives up. Reconciliation catches it.
                log.warn("FAKE-GATEWAY callback failed transactionId={} error={}",
                        transactionId, e.getClass().getSimpleName());
            }
        });
    }

    private Duration randomDelay() {
        long min = props.minDelay().toMillis();
        long max = props.maxDelay().toMillis();
        return Duration.ofMillis(min + ThreadLocalRandom.current().nextLong(max - min + 1));
    }
}
