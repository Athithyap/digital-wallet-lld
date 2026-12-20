package com.example.wallet.history;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.wallet.IntegrationTest;
import com.example.wallet.TestUsers;
import com.example.wallet.TestUsers.TestUser;
import com.jayway.jsonpath.JsonPath;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

class HistoryTest extends IntegrationTest {

    @Test
    void showsSentAndReceivedTogetherNewestFirst() throws Exception {
        TestUser asha = TestUsers.named(jdbc, "Asha Rao", 10_000);
        TestUser ravi = TestUsers.named(jdbc, "Ravi Kumar", 5_000);
        long t1 = TestUsers.transfer(jdbc, asha, ravi, 1_000);   // Asha: 9,000
        long t2 = TestUsers.transfer(jdbc, ravi, asha, 300);     // Asha: 9,300
        long t3 = TestUsers.transfer(jdbc, asha, ravi, 200);     // Asha: 9,100

        history(login(asha.phone(), asha.pin()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(4))
                .andExpect(jsonPath("$.items[0].transactionId").value(t3))
                .andExpect(jsonPath("$.items[0].direction").value("DEBIT"))
                .andExpect(jsonPath("$.items[0].amountPaise").value(200))
                .andExpect(jsonPath("$.items[0].balanceAfterPaise").value(9_100))
                .andExpect(jsonPath("$.items[0].counterpartyName").value("Ravi K."))
                .andExpect(jsonPath("$.items[1].transactionId").value(t2))
                .andExpect(jsonPath("$.items[1].direction").value("CREDIT"))
                .andExpect(jsonPath("$.items[1].balanceAfterPaise").value(9_300))
                .andExpect(jsonPath("$.items[2].transactionId").value(t1))
                .andExpect(jsonPath("$.items[2].direction").value("DEBIT"))
                .andExpect(jsonPath("$.items[3].type").value("SEED"))
                .andExpect(jsonPath("$.items[3].direction").value("CREDIT"))
                .andExpect(jsonPath("$.items[3].counterpartyName").doesNotExist())
                .andExpect(jsonPath("$.nextCursor").doesNotExist());

        // Same transfer, seen from the other side.
        history(login(ravi.phone(), ravi.pin()))
                .andExpect(jsonPath("$.items[0].transactionId").value(t3))
                .andExpect(jsonPath("$.items[0].direction").value("CREDIT"))
                .andExpect(jsonPath("$.items[0].counterpartyName").value("Asha R."));
    }

    @Test
    void cursorWalksEveryEntryExactlyOnce() throws Exception {
        TestUser me = TestUsers.active(jdbc, 100_000);
        TestUser other = TestUsers.active(jdbc, 0);
        for (int i = 0; i < 25; i++) {
            TestUsers.transfer(jdbc, me, other, 100);
        }
        String token = login(me.phone(), me.pin());
        List<Long> all = ids(body(history(token, "limit", "100")));   // 25 transfers + 1 opening balance

        List<Long> walked = new ArrayList<>();
        List<Integer> pageSizes = new ArrayList<>();
        String cursor = null;
        do {
            String body = cursor == null ? body(history(token, "limit", "10"))
                                         : body(history(token, "limit", "10", "cursor", cursor));
            List<Long> page = ids(body);
            walked.addAll(page);
            pageSizes.add(page.size());
            cursor = JsonPath.read(body, "$.nextCursor");
        } while (cursor != null);

        assertThat(all).hasSize(26);
        assertThat(pageSizes).containsExactly(10, 10, 6);
        assertThat(walked).containsExactlyElementsOf(all);
    }

    /**
     * The reason we don't use OFFSET. With "LIMIT 5 OFFSET 5", a new transfer arriving between
     * page 1 and page 2 pushes everything down one place, so page 2 would start with the old
     * 5th item again (a duplicate). The cursor means "below entry X", which doesn't move.
     */
    @Test
    void newTransferBetweenPagesDoesNotShiftThePageYouAreReading() throws Exception {
        TestUser me = TestUsers.active(jdbc, 100_000);
        TestUser other = TestUsers.active(jdbc, 0);
        for (int i = 0; i < 11; i++) {
            TestUsers.transfer(jdbc, me, other, 100);
        }
        String token = login(me.phone(), me.pin());
        List<Long> before = ids(body(history(token, "limit", "100")));   // 12 entries

        String page1 = body(history(token, "limit", "5"));
        long newTxn = TestUsers.transfer(jdbc, other, me, 50);            // arrives mid-scroll
        String page2 = body(history(token, "limit", "5", "cursor", JsonPath.read(page1, "$.nextCursor")));

        assertThat(ids(page1)).containsExactlyElementsOf(before.subList(0, 5));
        assertThat(ids(page2)).containsExactlyElementsOf(before.subList(5, 10));  // no repeat, no gap
        assertThat(ids(body(history(token, "limit", "5")))).first().isEqualTo(newTxn); // shows up on refresh
    }

    @Test
    void neverExposesTheOtherPersonsPhoneOrPersonalData() throws Exception {
        TestUser me = TestUsers.named(jdbc, "Asha Rao", 10_000);
        TestUser other = TestUsers.named(jdbc, "Ravi Kumar", 0);
        TestUsers.transfer(jdbc, me, other, 500);

        String body = body(history(login(me.phone(), me.pin())));

        assertThat(body)
                .doesNotContain(other.phone())
                .doesNotContain(other.phone().substring(6))   // not even the last 4 digits
                .doesNotContain("Kumar")                       // short name only
                .doesNotContainIgnoringCase("phone")
                .doesNotContainIgnoringCase("email")
                .doesNotContainIgnoringCase("pan");
        Map<String, Object> item = JsonPath.read(body, "$.items[0]");
        assertThat(item).containsOnlyKeys("transactionId", "type", "direction", "amountPaise",
                "balanceAfterPaise", "counterpartyName", "createdAt");
    }

    @Test
    void onlyShowsMyOwnEntriesWhateverParamsISend() throws Exception {
        TestUser me = TestUsers.active(jdbc, 1_000);
        TestUser b = TestUsers.active(jdbc, 5_000);
        TestUser c = TestUsers.active(jdbc, 0);
        TestUsers.transfer(jdbc, b, c, 700);   // nothing to do with me

        history(login(me.phone(), me.pin()), "userId", String.valueOf(b.id()), "walletId", String.valueOf(b.walletId()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items.length()").value(1))
                .andExpect(jsonPath("$.items[0].type").value("SEED"))
                .andExpect(jsonPath("$.items[0].amountPaise").value(1_000));
    }

    @Test
    void someoneElsesCursorOnlyMovesWithinMyOwnHistory() throws Exception {
        TestUser me = TestUsers.active(jdbc, 1_000);
        TestUser b = TestUsers.active(jdbc, 10_000);
        TestUser c = TestUsers.active(jdbc, 0);
        for (int i = 0; i < 5; i++) {
            TestUsers.transfer(jdbc, b, c, 100);
        }
        String bCursor = JsonPath.read(body(history(login(b.phone(), b.pin()), "limit", "2")), "$.nextCursor");

        String myToken = login(me.phone(), me.pin());
        List<Long> mine = ids(body(history(myToken, "limit", "100")));
        List<Long> withBCursor = ids(body(history(myToken, "cursor", bCursor)));

        assertThat(mine).containsAll(withBCursor);
    }

    @Test
    void newestBalanceAfterMatchesTheBalanceApi() throws Exception {
        TestUser me = TestUsers.active(jdbc, 10_000);
        TestUser other = TestUsers.active(jdbc, 3_000);
        TestUsers.transfer(jdbc, me, other, 2_500);
        TestUsers.transfer(jdbc, other, me, 400);
        String token = login(me.phone(), me.pin());

        Number balance = JsonPath.read(body(mockMvc.perform(get("/api/me/wallet")
                .header(HttpHeaders.AUTHORIZATION, bearer(token)))), "$.balancePaise");
        Number newestBalanceAfter = JsonPath.read(body(history(token)), "$.items[0].balanceAfterPaise");

        assertThat(balance.longValue()).isEqualTo(7_900).isEqualTo(newestBalanceAfter.longValue());
    }

    @Test
    void kycPendingUserCanSeeTheirHistory() throws Exception {
        history(login(MEERA, SEED_PIN))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.items[0].type").value("SEED"))
                .andExpect(jsonPath("$.items[0].amountPaise").value(100_000));
    }

    @Test
    void deactivatedUserIsBlocked() throws Exception {
        TestUser me = TestUsers.active(jdbc, 1_000);
        String token = login(me.phone(), me.pin());
        jdbc.update("UPDATE users SET status = 'INACTIVE' WHERE id = ?", me.id());

        history(token).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCOUNT_INACTIVE"));
    }

    @Test
    void rejectsBadCursorAndLimit() throws Exception {
        TestUser me = TestUsers.active(jdbc, 1_000);
        String token = login(me.phone(), me.pin());

        history(token, "cursor", "not-a-cursor").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_CURSOR"));
        history(token, "limit", "0").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_LIMIT"));
        history(token, "limit", "101").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_LIMIT"));
    }

    @Test
    void requiresToken() throws Exception {
        mockMvc.perform(get("/api/me/history")).andExpect(status().isUnauthorized());
    }

    // ---- helpers ----

    private ResultActions history(String token, String... params) throws Exception {
        MockHttpServletRequestBuilder request = get("/api/me/history").header(HttpHeaders.AUTHORIZATION, bearer(token));
        for (int i = 0; i < params.length; i += 2) {
            request.param(params[i], params[i + 1]);
        }
        return mockMvc.perform(request);
    }

    private static String body(ResultActions result) throws Exception {
        return result.andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    private static List<Long> ids(String body) {
        List<Number> raw = JsonPath.read(body, "$.items[*].transactionId");
        return raw.stream().map(Number::longValue).toList();
    }
}
