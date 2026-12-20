package com.example.wallet.transfer;

import static com.example.wallet.TestUsers.balance;
import static com.example.wallet.TestUsers.ledgerSum;
import static org.assertj.core.api.Assertions.assertThat;

import com.example.wallet.Concurrently;
import com.example.wallet.IntegrationTest;
import com.example.wallet.TestUsers;
import com.example.wallet.TestUsers.TestUser;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BrokenBarrierException;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * PROOF that the original design breaks. These tests PASS when the naive code misbehaves:
 * they pin down exactly HOW it goes wrong. The fixed TransferService must pass the opposite
 * assertions (TransferConcurrencyTest, TransferRaceTest).
 *
 * The pool is raised to 60 connections so all 50 requests can be inside a DB transaction at once.
 */
@TestPropertySource(properties = "spring.datasource.hikari.maximum-pool-size=60")
class NaiveTransferProofTest extends IntegrationTest {

    @Autowired
    TransactionTemplate tx;

    /**
     * 50 × ₹10 from a ₹100 wallet. A barrier holds every request right after its balance check
     * until all 50 have checked, so every one of them read "₹100" before anyone wrote.
     */
    @Test
    void fiftySimultaneousSendsAllPassTheCheckAndTheBooksStopAddingUp() throws Exception {
        TestUser asha = TestUsers.named(jdbc, "Asha Rao", 10_000);   // ₹100
        TestUser ravi = TestUsers.named(jdbc, "Ravi Kumar", 0);
        NaiveTransfer naive = new NaiveTransfer(jdbc, tx);
        CyclicBarrier allChecked = new CyclicBarrier(50);
        naive.afterCheck = () -> await(allChecked, 10);

        List<String> outcomes = Concurrently.run(50, () -> naive.send(asha, ravi, 1_000));

        Map<String, Long> counts = Concurrently.count(outcomes);
        long successes = counts.getOrDefault("SUCCESS", 0L);
        long ashaBalance = balance(jdbc, asha);
        long raviBalance = balance(jdbc, ravi);
        long ashaLedger = ledgerSum(jdbc, asha);
        long raviLedger = ledgerSum(jdbc, ravi);

        System.out.printf("""
                ---- NAIVE: 50 × ₹10 from a ₹100 wallet, all at once ----
                outcomes                 : %s
                "successful" sends       : %d  (only 10 were affordable)
                Asha balance             : %d paise   ledger says %d paise
                Ravi balance             : %d paise   ledger says %d paise
                money recorded as sent   : %d paise
                ----------------------------------------------------------
                """, counts, successes, ashaBalance, ashaLedger, raviBalance, raviLedger, successes * 1_000);

        assertThat(successes).as("more sends succeeded than the balance allowed").isGreaterThan(10);
        assertThat(ashaLedger).as("Asha's ledger no longer matches her balance").isNotEqualTo(ashaBalance);
        assertThat(raviLedger).as("Ravi's ledger no longer matches his balance").isNotEqualTo(raviBalance);
        assertThat(ashaLedger).as("by the ledger, Asha is overdrawn").isNegative();
    }

    /**
     * A→B and B→A at once. Each updates its OWN sender row first (locking it), then waits at
     * the barrier, then tries the other row, which the other request holds. Circular wait:
     * Postgres notices after deadlock_timeout (1s by default) and kills one with SQLSTATE 40P01.
     */
    @Test
    void oppositeTransfersWithoutLockOrderingDeadlock() throws Exception {
        TestUser a = TestUsers.active(jdbc, 10_000);
        TestUser b = TestUsers.active(jdbc, 10_000);
        NaiveTransfer naive = new NaiveTransfer(jdbc, tx);
        CyclicBarrier bothHoldOneLock = new CyclicBarrier(2);
        naive.betweenUpdates = () -> await(bothHoldOneLock, 5);

        List<Callable<String>> tasks = List.of(
                () -> naive.send(a, b, 1_000),
                () -> naive.send(b, a, 1_000));
        List<String> outcomes = Concurrently.run(tasks);

        System.out.println("---- NAIVE: A→B and B→A at once → " + outcomes);
        assertThat(outcomes).as("one request is killed as the deadlock victim").contains("SQLSTATE 40P01");
    }

    private static void await(CyclicBarrier barrier, int seconds) {
        try {
            barrier.await(seconds, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (BrokenBarrierException | TimeoutException e) {
            // someone didn't arrive in time; carry on (the assertions will show it)
        }
    }
}
