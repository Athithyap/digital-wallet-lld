package com.example.wallet.transfer;

import static com.example.wallet.TestUsers.balance;
import static com.example.wallet.TestUsers.ledgerSum;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.wallet.Concurrently;
import com.example.wallet.IntegrationTest;
import com.example.wallet.TestUsers;
import com.example.wallet.TestUsers.TestUser;
import com.jayway.jsonpath.JsonPath;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

class IdempotencyTest extends IntegrationTest {

    @Autowired
    TransferService transfers;

    @Test
    void retryWithTheSameKeyGetsTheSameResponseAndMovesMoneyOnce() throws Exception {
        TestUser asha = TestUsers.named(jdbc, "Asha Rao", 10_000);
        TestUser ravi = TestUsers.named(jdbc, "Ravi Kumar", 0);
        String token = login(asha.phone(), asha.pin());
        String key = UUID.randomUUID().toString();

        String first = send(token, key, ravi.phone(), 2_500)
                .andExpect(status().isCreated())
                .andExpect(header().doesNotExist("Idempotent-Replayed"))
                .andReturn().getResponse().getContentAsString();
        String retry = send(token, key, ravi.phone(), 2_500)
                .andExpect(status().isCreated())                         // same status code
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andReturn().getResponse().getContentAsString();

        assertThat(retry).isEqualTo(first);                              // same body, byte for byte
        assertThat(balance(jdbc, asha)).isEqualTo(7_500);                // moved once
        assertThat(balance(jdbc, ravi)).isEqualTo(2_500);
        assertThat(countTransfersFrom(asha)).isEqualTo(1);
        assertThat(ledgerSum(jdbc, asha)).isEqualTo(balance(jdbc, asha));
    }

    @Test
    void sameKeyWithADifferentAmountIsRejected() throws Exception {
        TestUser me = TestUsers.active(jdbc, 10_000);
        TestUser other = TestUsers.active(jdbc, 0);
        String token = login(me.phone(), me.pin());
        String key = UUID.randomUUID().toString();
        send(token, key, other.phone(), 1_000).andExpect(status().isCreated());

        send(token, key, other.phone(), 9_000)
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));

        assertThat(balance(jdbc, me)).isEqualTo(9_000);
        assertThat(countTransfersFrom(me)).isEqualTo(1);
    }

    @Test
    void sameKeyWithADifferentReceiverIsRejected() throws Exception {
        TestUser me = TestUsers.active(jdbc, 10_000);
        TestUser b = TestUsers.active(jdbc, 0);
        TestUser c = TestUsers.active(jdbc, 0);
        String token = login(me.phone(), me.pin());
        String key = UUID.randomUUID().toString();
        send(token, key, b.phone(), 1_000).andExpect(status().isCreated());

        send(token, key, c.phone(), 1_000)
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));

        assertThat(balance(jdbc, c)).isZero();
    }

    @Test
    void insufficientFundsIsReplayedEvenAfterTheBalanceGoesUp() throws Exception {
        TestUser me = TestUsers.active(jdbc, 1_000);
        TestUser friend = TestUsers.active(jdbc, 50_000);
        TestUser other = TestUsers.active(jdbc, 0);
        String token = login(me.phone(), me.pin());
        String key = UUID.randomUUID().toString();

        String first = send(token, key, other.phone(), 5_000)
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("INSUFFICIENT_FUNDS"))
                .andReturn().getResponse().getContentAsString();
        TestUsers.transfer(jdbc, friend, me, 10_000);   // now I could afford it…

        // …but a retry with the SAME key is the same request: same answer.
        String retry = send(token, key, other.phone(), 5_000)
                .andExpect(status().isUnprocessableEntity())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andReturn().getResponse().getContentAsString();
        assertThat((Object) JsonPath.read(retry, "$.transactionId")).isEqualTo(JsonPath.read(first, "$.transactionId"));
        assertThat(balance(jdbc, other)).isZero();

        // A NEW key is a new attempt.
        send(token, UUID.randomUUID().toString(), other.phone(), 5_000).andExpect(status().isCreated());
    }

    @Test
    void retryStillReplaysSuccessAfterTheReceiverIsDeactivated() throws Exception {
        TestUser me = TestUsers.active(jdbc, 10_000);
        TestUser other = TestUsers.active(jdbc, 0);
        String token = login(me.phone(), me.pin());
        String key = UUID.randomUUID().toString();
        send(token, key, other.phone(), 1_000).andExpect(status().isCreated());

        jdbc.update("UPDATE users SET status = 'INACTIVE' WHERE id = ?", other.id());

        // The money already moved. Answering 403 now would make the client think it didn't.
        send(token, key, other.phone(), 1_000)
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.status").value("SUCCESS"));
        assertThat(balance(jdbc, other)).isEqualTo(1_000);
    }

    @Test
    void aRejectedRequestDoesNotUseUpTheKey() throws Exception {
        TestUser me = TestUsers.active(jdbc, 10_000);
        TestUser other = TestUsers.active(jdbc, 0);
        String token = login(me.phone(), me.pin());
        String key = UUID.randomUUID().toString();

        send(token, key, "6000000000", 1_000).andExpect(status().isNotFound());   // typo in the phone
        send(token, key, other.phone(), 1_000).andExpect(status().isCreated());   // corrected, same key

        assertThat(balance(jdbc, other)).isEqualTo(1_000);
    }

    @Test
    void keysAreScopedPerUser() throws Exception {
        TestUser a = TestUsers.active(jdbc, 10_000);
        TestUser b = TestUsers.active(jdbc, 10_000);
        TestUser c = TestUsers.active(jdbc, 0);
        String sharedKey = "order-123";

        send(login(a.phone(), a.pin()), sharedKey, c.phone(), 1_000)
                .andExpect(status().isCreated()).andExpect(header().doesNotExist("Idempotent-Replayed"));
        send(login(b.phone(), b.pin()), sharedKey, c.phone(), 1_000)
                .andExpect(status().isCreated()).andExpect(header().doesNotExist("Idempotent-Replayed"));

        assertThat(balance(jdbc, c)).isEqualTo(2_000);
    }

    /** A client that times out and fires the same request 20 times at once. */
    @Test
    void twentyIdenticalRequestsAtTheSameMomentMoveMoneyOnce() throws Exception {
        TestUser me = TestUsers.active(jdbc, 10_000);
        TestUser other = TestUsers.active(jdbc, 0);
        String key = UUID.randomUUID().toString();

        List<String> outcomes = Concurrently.run(20, () -> {
            TransferResult r = transfers.send(me.id(), other.phone(), 1_000, key);
            return r.response().status() + " #" + r.response().transactionId() + (r.replayed() ? " replayed" : " original");
        });

        Map<String, Long> counts = Concurrently.count(outcomes);
        assertThat(counts).hasSize(2);   // one "original", one "replayed" line, same transaction id
        assertThat(counts.entrySet()).anySatisfy(e -> {
            assertThat(e.getKey()).startsWith("SUCCESS #").endsWith(" original");
            assertThat(e.getValue()).isEqualTo(1);
        });
        assertThat(counts.entrySet()).anySatisfy(e -> {
            assertThat(e.getKey()).startsWith("SUCCESS #").endsWith(" replayed");
            assertThat(e.getValue()).isEqualTo(19);
        });
        assertThat(balance(jdbc, me)).isEqualTo(9_000);
        assertThat(balance(jdbc, other)).isEqualTo(1_000);
        assertThat(countTransfersFrom(me)).isEqualTo(1);
    }

    @Test
    void sameKeyDifferentAmountsAtTheSameMomentOnlyOneGoesThrough() throws Exception {
        TestUser me = TestUsers.active(jdbc, 10_000);
        TestUser other = TestUsers.active(jdbc, 0);
        String key = UUID.randomUUID().toString();

        List<Callable<String>> tasks = List.of(
                () -> transfers.send(me.id(), other.phone(), 1_000, key).response().status(),
                () -> transfers.send(me.id(), other.phone(), 2_000, key).response().status());
        List<String> outcomes = Concurrently.run(tasks);

        assertThat(outcomes).containsExactlyInAnyOrder("SUCCESS", "IDEMPOTENCY_KEY_REUSED");
        assertThat(countTransfersFrom(me)).isEqualTo(1);
        assertThat(balance(jdbc, me) + balance(jdbc, other)).isEqualTo(10_000);
    }

    // ---- helpers ----

    private long countTransfersFrom(TestUser user) {
        return jdbc.queryForObject("SELECT count(*) FROM transactions WHERE from_wallet_id = ?", Long.class, user.walletId());
    }

    private ResultActions send(String token, String key, String toPhone, long amountPaise) throws Exception {
        return mockMvc.perform(post("/api/me/transfers")
                .header(HttpHeaders.AUTHORIZATION, bearer(token))
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"toPhone\":\"" + toPhone + "\",\"amountPaise\":" + amountPaise + "}"));
    }
}
