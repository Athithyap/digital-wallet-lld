package com.example.wallet.transfer;

import static com.example.wallet.TestUsers.balance;
import static com.example.wallet.TestUsers.ledgerSum;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.wallet.IntegrationTest;
import com.example.wallet.TestUsers;
import com.example.wallet.TestUsers.TestUser;
import com.jayway.jsonpath.JsonPath;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

/** One request at a time. These should pass even on the naive (no-lock) version. */
class TransferTest extends IntegrationTest {

    @Test
    void successMovesMoneyAndWritesBothLedgerEntries() throws Exception {
        TestUser asha = TestUsers.named(jdbc, "Asha Rao", 10_000);
        TestUser ravi = TestUsers.named(jdbc, "Ravi Kumar", 0);

        String body = send(asha, ravi.phone(), 2_500)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.amountPaise").value(2_500))
                .andExpect(jsonPath("$.balanceAfterPaise").value(7_500))
                .andExpect(jsonPath("$.toName").value("Ravi K."))
                .andReturn().getResponse().getContentAsString();

        assertThat(body).doesNotContain(ravi.phone());
        long txnId = ((Number) JsonPath.read(body, "$.transactionId")).longValue();
        assertThat(balance(jdbc, asha)).isEqualTo(7_500);
        assertThat(balance(jdbc, ravi)).isEqualTo(2_500);
        assertThat(jdbc.queryForList(
                "SELECT wallet_id, amount_paise, balance_after_paise FROM ledger_entries WHERE transaction_id = ? ORDER BY amount_paise",
                txnId))
                .containsExactly(
                        Map.<String, Object>of("wallet_id", asha.walletId(), "amount_paise", -2_500L, "balance_after_paise", 7_500L),
                        Map.<String, Object>of("wallet_id", ravi.walletId(), "amount_paise", 2_500L, "balance_after_paise", 2_500L));
    }

    @Test
    void sendingTheExactBalanceIsAllowed() throws Exception {
        TestUser me = TestUsers.active(jdbc, 1_000);
        TestUser other = TestUsers.active(jdbc, 0);

        send(me, other.phone(), 1_000).andExpect(status().isCreated());

        assertThat(balance(jdbc, me)).isZero();
    }

    @Test
    void insufficientFundsIsRecordedAsFailedAndMovesNothing() throws Exception {
        TestUser me = TestUsers.active(jdbc, 1_000);
        TestUser other = TestUsers.active(jdbc, 0);

        String body = send(me, other.phone(), 1_001)
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("INSUFFICIENT_FUNDS"))
                .andExpect(jsonPath("$.transactionId").isNumber())
                .andReturn().getResponse().getContentAsString();

        long txnId = ((Number) JsonPath.read(body, "$.transactionId")).longValue();
        assertThat(jdbc.queryForMap("SELECT status, failure_reason FROM transactions WHERE id = ?", txnId))
                .containsEntry("status", "FAILED").containsEntry("failure_reason", "INSUFFICIENT_FUNDS");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ledger_entries WHERE transaction_id = ?", Long.class, txnId))
                .isZero();
        assertThat(balance(jdbc, me)).isEqualTo(1_000);
        assertThat(balance(jdbc, other)).isZero();
    }

    // ---- validation order: every check happens before any money moves ----

    @Test
    void amountIsCheckedFirstEvenBeforeTheReceiverIsLookedUp() throws Exception {
        TestUser me = TestUsers.active(jdbc, 1_000);

        send(me, "6000000000", 0)  // receiver doesn't exist either; amount wins
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.detail").value("amountPaise: must be greater than 0"));
        send(me, "6000000000", -500).andExpect(status().isBadRequest());
        assertNothingMoved(me, 1_000);
    }

    @Test
    void unknownReceiverIs404() throws Exception {
        TestUser me = TestUsers.active(jdbc, 1_000);

        send(me, "6000000000", 100)
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("RECEIVER_NOT_FOUND"));
        assertNothingMoved(me, 1_000);
    }

    @Test
    void cannotSendToYourself() throws Exception {
        TestUser me = TestUsers.active(jdbc, 1_000);

        send(me, me.phone(), 100)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("SELF_TRANSFER"));
        assertNothingMoved(me, 1_000);
    }

    @Test
    void kycPendingUserCannotSend() throws Exception {
        TestUser pending = TestUsers.create(jdbc, "PENDING", "ACTIVE", 1_000);
        TestUser other = TestUsers.active(jdbc, 0);

        send(pending, other.phone(), 100)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("KYC_NOT_VERIFIED"));
        assertNothingMoved(pending, 1_000);
        assertThat(balance(jdbc, other)).isZero();
    }

    @Test
    void inactiveReceiverCannotReceive() throws Exception {
        TestUser me = TestUsers.active(jdbc, 1_000);
        TestUser inactive = TestUsers.create(jdbc, "VERIFIED", "INACTIVE", 0);

        send(me, inactive.phone(), 100)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("RECEIVER_NOT_ALLOWED"));
        assertNothingMoved(me, 1_000);
    }

    @Test
    void idempotencyKeyIsRequired() throws Exception {
        TestUser me = TestUsers.active(jdbc, 1_000);
        TestUser other = TestUsers.active(jdbc, 0);

        mockMvc.perform(post("/api/me/transfers")
                        .header(HttpHeaders.AUTHORIZATION, bearer(login(me.phone(), me.pin())))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json(other.phone(), 100)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REQUIRED"));
        assertNothingMoved(me, 1_000);
    }

    @Test
    void oneAtATimeTheBooksBalance() throws Exception {
        TestUser a = TestUsers.active(jdbc, 10_000);
        TestUser b = TestUsers.active(jdbc, 5_000);
        TestUser c = TestUsers.active(jdbc, 0);

        send(a, b.phone(), 3_000).andExpect(status().isCreated());
        send(b, c.phone(), 7_000).andExpect(status().isCreated());
        send(c, a.phone(), 2_000).andExpect(status().isCreated());

        assertThat(balance(jdbc, a) + balance(jdbc, b) + balance(jdbc, c)).isEqualTo(15_000);
        for (TestUser u : new TestUser[] {a, b, c}) {
            assertThat(ledgerSum(jdbc, u)).as("ledger of user %d", u.id()).isEqualTo(balance(jdbc, u));
        }
    }

    @Test
    void requiresToken() throws Exception {
        mockMvc.perform(post("/api/me/transfers")
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json("9000000002", 100)))
                .andExpect(status().isUnauthorized());
    }

    // ---- helpers ----

    private void assertNothingMoved(TestUser sender, long expectedBalance) {
        assertThat(balance(jdbc, sender)).isEqualTo(expectedBalance);
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM transactions WHERE from_wallet_id = ?", Long.class, sender.walletId()))
                .as("no transaction row for a rejected request").isZero();
    }

    private ResultActions send(TestUser from, String toPhone, long amountPaise) throws Exception {
        return send(login(from.phone(), from.pin()), UUID.randomUUID().toString(), toPhone, amountPaise);
    }

    private ResultActions send(String token, String key, String toPhone, long amountPaise) throws Exception {
        return mockMvc.perform(post("/api/me/transfers")
                .header(HttpHeaders.AUTHORIZATION, bearer(token))
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content(json(toPhone, amountPaise)));
    }

    private static String json(String toPhone, long amountPaise) {
        return "{\"toPhone\":\"" + toPhone + "\",\"amountPaise\":" + amountPaise + "}";
    }
}
