package com.example.wallet.transfer;

import static com.example.wallet.TestUsers.balance;
import static com.example.wallet.TestUsers.ledgerSum;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.example.wallet.Concurrently;
import com.example.wallet.IntegrationTest;
import com.example.wallet.TestUsers;
import com.example.wallet.TestUsers.TestUser;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Real, untimed races against the locked TransferService: 50 senders on one wallet, and
 * 20 + 20 transfers in opposite directions. These assert what MUST be true. If one
 * fails, the soft-assertion report lists every broken rule at once.
 */
class TransferConcurrencyTest extends IntegrationTest {

    @Autowired
    TransferService transfers;

    @Test
    void fiftyParallelTenRupeeSendsFromAHundredRupeeWallet() throws Exception {
        TestUser asha = TestUsers.active(jdbc, 10_000);   // ₹100
        TestUser ravi = TestUsers.active(jdbc, 0);

        List<String> outcomes = Concurrently.run(50,
                () -> transfers.send(asha.id(), ravi.phone(), 1_000, UUID.randomUUID().toString()).response().status());

        Map<String, Long> counts = Concurrently.count(outcomes);
        long ashaBalance = balance(jdbc, asha);
        long raviBalance = balance(jdbc, ravi);
        assertSoftly(s -> {
            s.assertThat(counts).as("outcomes").containsOnlyKeys("SUCCESS", "FAILED");
            s.assertThat(counts.get("SUCCESS")).as("successful sends (₹100 / ₹10)").isEqualTo(10L);
            s.assertThat(ashaBalance).as("Asha's balance").isZero();
            s.assertThat(raviBalance).as("Ravi's balance").isEqualTo(10_000);
            s.assertThat(ashaBalance + raviBalance).as("money in the system").isEqualTo(10_000);
            s.assertThat(ledgerSum(jdbc, asha)).as("Asha's ledger vs balance").isEqualTo(ashaBalance);
            s.assertThat(ledgerSum(jdbc, ravi)).as("Ravi's ledger vs balance").isEqualTo(raviBalance);
        });
    }

    @Test
    void sendingInOppositeDirectionsAtOnceNeitherDeadlocksNorLosesMoney() throws Exception {
        TestUser a = TestUsers.active(jdbc, 100_000);
        TestUser b = TestUsers.active(jdbc, 100_000);
        List<Callable<String>> tasks = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            tasks.add(() -> transfers.send(a.id(), b.phone(), 100, UUID.randomUUID().toString()).response().status());
            tasks.add(() -> transfers.send(b.id(), a.phone(), 100, UUID.randomUUID().toString()).response().status());
        }

        Map<String, Long> counts = Concurrently.count(Concurrently.run(tasks));
        long aBalance = balance(jdbc, a);
        long bBalance = balance(jdbc, b);
        assertSoftly(s -> {
            s.assertThat(counts).as("every send should succeed (no deadlock errors)").containsOnlyKeys("SUCCESS");
            s.assertThat(aBalance).as("A: sent 20×₹1, received 20×₹1").isEqualTo(100_000);
            s.assertThat(bBalance).as("B: sent 20×₹1, received 20×₹1").isEqualTo(100_000);
            s.assertThat(ledgerSum(jdbc, a)).as("A's ledger vs balance").isEqualTo(aBalance);
            s.assertThat(ledgerSum(jdbc, b)).as("B's ledger vs balance").isEqualTo(bBalance);
        });
    }
}
