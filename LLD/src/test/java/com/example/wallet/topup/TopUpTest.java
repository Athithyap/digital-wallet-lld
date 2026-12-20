package com.example.wallet.topup;

import static com.example.wallet.TestUsers.balance;
import static com.example.wallet.TestUsers.ledgerSum;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.wallet.IntegrationTest;
import com.example.wallet.TestDoubles.ScriptedGateway;
import com.example.wallet.TestUsers;
import com.example.wallet.TestUsers.TestUser;
import com.example.wallet.gateway.GatewayOutcome;
import com.jayway.jsonpath.JsonPath;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

class TopUpTest extends IntegrationTest {

    @Autowired
    TopUpService topUps;

    @Autowired
    PendingTimeoutSweeper sweeper;

    @Autowired
    ScriptedGateway gateway;

    TestUser me;
    String token;

    @BeforeEach
    void setUp() throws Exception {
        me = TestUsers.active(jdbc, 1_000);
        token = login(me.phone(), me.pin());
    }

    @Test
    void startReturns202PendingAndChargesTheGatewayOnce() throws Exception {
        long id = start(50_000, UUID.randomUUID().toString())
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(header().exists(HttpHeaders.LOCATION))
                .andReturn().getResponse().getContentAsString().transform(TopUpTest::id);

        assertSoftly(s -> {
            s.assertThat(gateway.chargesFor(id)).isEqualTo(1);
            s.assertThat(balance(jdbc, me)).as("no money until the gateway says CAPTURED").isEqualTo(1_000);
        });
    }

    @Test
    void capturedCallbackCreditsTheWalletAndWritesTheLedger() throws Exception {
        long id = startOk(50_000);

        assertThat(topUps.handleCallback(id, 50_000, GatewayOutcome.CAPTURED)).isEqualTo(CallbackResult.CREDITED);

        poll(id).andExpect(jsonPath("$.status").value("SUCCESS"));
        assertSoftly(s -> {
            s.assertThat(balance(jdbc, me)).isEqualTo(51_000);
            s.assertThat(ledgerSum(jdbc, me)).isEqualTo(51_000);
        });
    }

    @Test
    void duplicateCallbackCreditsOnlyOnce() {
        long id = startOkUnchecked(20_000);

        assertSoftly(s -> {
            s.assertThat(topUps.handleCallback(id, 20_000, GatewayOutcome.CAPTURED)).isEqualTo(CallbackResult.CREDITED);
            s.assertThat(topUps.handleCallback(id, 20_000, GatewayOutcome.CAPTURED)).isEqualTo(CallbackResult.ALREADY_FINISHED);
            s.assertThat(balance(jdbc, me)).isEqualTo(21_000);
        });
    }

    @Test
    void declinedCallbackFailsTheTopUpAndMovesNothing() throws Exception {
        long id = startOk(30_000);

        assertThat(topUps.handleCallback(id, 30_000, GatewayOutcome.DECLINED)).isEqualTo(CallbackResult.MARKED_FAILED);

        poll(id).andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.failureReason").value("DECLINED"));
        assertThat(balance(jdbc, me)).isEqualTo(1_000);
    }

    @Test
    void exactlyOneLakhIsAccepted() throws Exception {
        start(10_000_000, UUID.randomUUID().toString()).andExpect(jsonPath("$.status").value("PENDING"));
    }

    @Test
    void overOneLakhIs422AndNothingIsChargedOrStored() throws Exception {
        for (long amount : new long[] {10_000_001L, Long.MAX_VALUE}) {
            String key = UUID.randomUUID().toString();
            mockMvc.perform(topUpRequest(amount, key))
                    .andExpect(status().isUnprocessableEntity())
                    .andExpect(jsonPath("$.code").value("TOPUP_LIMIT_EXCEEDED"))
                    .andExpect(jsonPath("$.maxAmountPaise").value(10_000_000));
            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM transactions WHERE initiated_by = ? AND idempotency_key = ?",
                    Long.class, me.id(), key)).isZero();
        }
        assertThat(gateway.charges).noneMatch(c -> c.amountPaise() > 10_000_000);
    }

    /** Gateway (scripted) has no record of the charge, so reconciliation times it out. */
    @Test
    void noCallbackForMoreThan60sIsTimedOutBySweeper() throws Exception {
        long id = startOk(40_000);
        backdate(id, 120);

        sweeper.sweepOnce();

        poll(id).andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.failureReason").value("TIMED_OUT"));
    }

    @Test
    void sweeperLeavesYoungPendingTopUpsAlone() throws Exception {
        long id = startOk(40_000);
        backdate(id, 30);

        sweeper.sweepOnce();

        poll(id).andExpect(jsonPath("$.status").value("PENDING"));
    }

    @Test
    void captureArrivingAfterTimeoutIsRefundedNotCredited() throws Exception {
        long id = startOk(40_000);
        backdate(id, 120);
        sweeper.sweepOnce();

        CallbackResult result = topUps.handleCallback(id, 40_000, GatewayOutcome.CAPTURED);

        poll(id).andExpect(jsonPath("$.status").value("FAILED"));
        assertSoftly(s -> {
            s.assertThat(result).isEqualTo(CallbackResult.LATE_CAPTURE_REFUND_REQUESTED);
            s.assertThat(balance(jdbc, me)).as("the user was told FAILED; never credit after that").isEqualTo(1_000);
            s.assertThat(gateway.refundsFor(id)).isEqualTo(1);
        });
    }

    @Test
    void callbackWithWrongAmountChangesNothing() throws Exception {
        long id = startOk(10_000);

        assertThat(topUps.handleCallback(id, 99_999, GatewayOutcome.CAPTURED)).isEqualTo(CallbackResult.AMOUNT_MISMATCH);

        poll(id).andExpect(jsonPath("$.status").value("PENDING"));
        assertThat(balance(jdbc, me)).isEqualTo(1_000);
    }

    @Test
    void gatewayUnreachableFailsImmediately() throws Exception {
        gateway.unavailableForAmount.add(12_345L);

        start(12_345, UUID.randomUUID().toString())
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.failureReason").value("GATEWAY_UNAVAILABLE"));
    }

    @Test
    void retryWithSameKeyReplaysAndDoesNotChargeAgain() throws Exception {
        String key = UUID.randomUUID().toString();
        long id = start(25_000, key).andReturn().getResponse().getContentAsString().transform(TopUpTest::id);
        topUps.handleCallback(id, 25_000, GatewayOutcome.CAPTURED);

        start(25_000, key)
                .andExpect(header().string("Idempotent-Replayed", "true"))
                .andExpect(jsonPath("$.transactionId").value(id))
                .andExpect(jsonPath("$.status").value("SUCCESS"));
        assertSoftly(s -> {
            s.assertThat(gateway.chargesFor(id)).isEqualTo(1);
            s.assertThat(balance(jdbc, me)).isEqualTo(26_000);
        });
    }

    @Test
    void sameKeyDifferentAmountIs422() throws Exception {
        String key = UUID.randomUUID().toString();
        start(25_000, key);

        mockMvc.perform(topUpRequest(26_000, key))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
    }

    @Test
    void someoneElsesTopUpIs404() throws Exception {
        long id = startOk(5_000);
        TestUser other = TestUsers.active(jdbc, 0);

        mockMvc.perform(get("/api/me/topups/" + id)
                        .header(HttpHeaders.AUTHORIZATION, bearer(login(other.phone(), other.pin()))))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("TOPUP_NOT_FOUND"));
    }

    @Test
    void validation() throws Exception {
        mockMvc.perform(topUpRequest(0, UUID.randomUUID().toString()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"));
        mockMvc.perform(post("/api/me/topups")
                        .header(HttpHeaders.AUTHORIZATION, bearer(token))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amountPaise\":100}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REQUIRED"));
    }

    // ---------- helpers ----------

    private ResultActions start(long amountPaise, String key) throws Exception {
        return mockMvc.perform(topUpRequest(amountPaise, key)).andExpect(status().isAccepted());
    }

    private org.springframework.test.web.servlet.RequestBuilder topUpRequest(long amountPaise, String key) {
        return post("/api/me/topups")
                .header(HttpHeaders.AUTHORIZATION, bearer(token))
                .header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"amountPaise\":" + amountPaise + "}");
    }

    private long startOk(long amountPaise) throws Exception {
        return start(amountPaise, UUID.randomUUID().toString()).andReturn().getResponse().getContentAsString()
                .transform(TopUpTest::id);
    }

    private long startOkUnchecked(long amountPaise) {
        return topUps.start(me.id(), amountPaise, UUID.randomUUID().toString()).response().transactionId();
    }

    private ResultActions poll(long id) throws Exception {
        return mockMvc.perform(get("/api/me/topups/" + id).header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(status().isOk());
    }

    private void backdate(long id, int seconds) {
        jdbc.update("UPDATE transactions SET created_at = now() - make_interval(secs => ?) WHERE id = ?", seconds, id);
    }

    private static long id(String json) {
        return ((Number) JsonPath.read(json, "$.transactionId")).longValue();
    }
}
