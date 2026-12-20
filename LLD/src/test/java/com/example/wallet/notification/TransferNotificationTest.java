package com.example.wallet.notification;

import static com.example.wallet.TestDoubles.eventually;
import static com.example.wallet.TestUsers.balance;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.wallet.IntegrationTest;
import com.example.wallet.TestDoubles.RecordingNotifier;
import com.example.wallet.TestUsers;
import com.example.wallet.TestUsers.TestUser;
import com.example.wallet.transfer.TransferService;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.transaction.support.TransactionTemplate;

class TransferNotificationTest extends IntegrationTest {

    private static final Duration WAIT = Duration.ofSeconds(3);
    /** How long we wait before concluding "nothing was sent". Long enough for the async thread on a normal machine. */
    private static final long QUIET_MS = 500;

    @Autowired RecordingNotifier notifier;
    @Autowired TransferService transfers;
    @Autowired ApplicationEventPublisher events;
    @Autowired TransactionTemplate tx;

    @Test
    void successNotifiesBothUsers() throws Exception {
        TestUser asha = TestUsers.named(jdbc, "Asha Rao", 10_000);
        TestUser ravi = TestUsers.named(jdbc, "Ravi Kumar", 0);

        transfers.send(asha.id(), ravi.phone(), 2_550, UUID.randomUUID().toString());

        assertThat(eventually(WAIT, () -> notifier.to(asha.id()).size() == 1 && notifier.to(ravi.id()).size() == 1)).isTrue();
        assertThat(notifier.to(asha.id()).getFirst().message()).isEqualTo("You sent ₹25.50 to Ravi K.");
        assertThat(notifier.to(ravi.id()).getFirst().message()).isEqualTo("You received ₹25.50 from Asha R.");
    }

    @Test
    void insufficientFundsNotifiesNobody() throws Exception {
        TestUser a = TestUsers.active(jdbc, 100);
        TestUser b = TestUsers.active(jdbc, 0);

        assertThat(transfers.send(a.id(), b.phone(), 500, UUID.randomUUID().toString()).response().status()).isEqualTo("FAILED");

        Thread.sleep(QUIET_MS);
        assertThat(notifier.to(a.id())).isEmpty();
        assertThat(notifier.to(b.id())).isEmpty();
    }

    @Test
    void replayDoesNotNotifyAgain() throws Exception {
        TestUser a = TestUsers.active(jdbc, 10_000);
        TestUser b = TestUsers.active(jdbc, 0);
        String key = UUID.randomUUID().toString();

        transfers.send(a.id(), b.phone(), 1_000, key);
        transfers.send(a.id(), b.phone(), 1_000, key);

        assertThat(eventually(WAIT, () -> notifier.to(b.id()).size() == 1)).isTrue();
        Thread.sleep(QUIET_MS);
        assertThat(notifier.to(b.id())).hasSize(1);
    }

    /** The event is published, then the transaction rolls back: AFTER_COMMIT must drop it. */
    @Test
    void rolledBackTransactionNotifiesNobody() throws Exception {
        TestUser a = TestUsers.active(jdbc, 0);
        TestUser b = TestUsers.active(jdbc, 0);

        tx.executeWithoutResult(s -> {
            events.publishEvent(new TransferCompleted(-1, a.id(), b.id(), 100, "A", "B"));
            s.setRollbackOnly();
        });

        Thread.sleep(QUIET_MS);
        assertThat(notifier.to(a.id())).isEmpty();
    }

    @Test
    void deliveredOnAnotherThreadAfterCommit() throws Exception {
        TestUser a = TestUsers.active(jdbc, 0);
        TestUser b = TestUsers.active(jdbc, 0);

        tx.executeWithoutResult(s -> events.publishEvent(new TransferCompleted(-1, a.id(), b.id(), 100, "A", "B")));

        assertThat(eventually(WAIT, () -> notifier.to(a.id()).size() == 1)).isTrue();
        assertThat(notifier.to(a.id()).getFirst().threadId()).isNotEqualTo(Thread.currentThread().threadId());
    }

    @Test
    void failingNotificationDoesNotUndoTheTransfer() throws Exception {
        TestUser a = TestUsers.active(jdbc, 10_000);
        TestUser b = TestUsers.active(jdbc, 0);
        notifier.failFor.add(b.id());

        mockMvc.perform(post("/api/me/transfers")
                        .header(HttpHeaders.AUTHORIZATION, bearer(login(a.phone(), a.pin())))
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"toPhone\":\"" + b.phone() + "\",\"amountPaise\":1000}"))
                .andExpect(status().isCreated());

        assertThat(eventually(WAIT, () -> notifier.to(a.id()).size() == 1))
                .as("the sender is still notified when the receiver's push fails").isTrue();
        assertThat(balance(jdbc, a)).isEqualTo(9_000);
        assertThat(balance(jdbc, b)).isEqualTo(1_000);
    }
}
