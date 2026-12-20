package com.example.wallet.error;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.wallet.IntegrationTest;
import com.example.testsupport.BoomController;
import com.example.wallet.TestUsers;
import com.example.wallet.TestUsers.TestUser;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.ResultMatcher;

/** Every error: problem+json, a stable code, no stack trace, no exception class names, no echoed input. */
class ErrorResponseTest extends IntegrationTest {

    String token;

    @BeforeEach
    void setUp() throws Exception {
        TestUser me = TestUsers.active(jdbc, 10_000);
        token = login(me.phone(), me.pin());
    }

    @Test
    void noTokenIs401Json() throws Exception {
        expectProblem(mockMvc.perform(get("/api/me/wallet")), 401, "UNAUTHENTICATED")
                .andExpect(header().exists(HttpHeaders.WWW_AUTHENTICATE));
    }

    @Test
    void badTokenIs401AndIsNotEchoed() throws Exception {
        String bad = token + "tampered";
        expectProblem(mockMvc.perform(get("/api/me/wallet").header(HttpHeaders.AUTHORIZATION, bearer(bad))),
                401, "INVALID_TOKEN")
                .andExpect(content().string(not(containsString(bad))));
    }

    @Test
    void malformedJsonIs400() throws Exception {
        expectProblem(mockMvc.perform(post("/api/me/transfers").header(HttpHeaders.AUTHORIZATION, bearer(token))
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON).content("{\"toPhone\": 98")),
                400, "MALFORMED_REQUEST");
    }

    /** Found by live probing (step 7): these used to be accepted, and 1.5 became 1 paise. */
    @ParameterizedTest
    @ValueSource(strings = {"1.5", "\"100\"", "1e3", "true"})
    void amountMustBeAJsonInteger(String amount) throws Exception {
        expectProblem(mockMvc.perform(post("/api/me/transfers").header(HttpHeaders.AUTHORIZATION, bearer(token))
                        .header("Idempotency-Key", UUID.randomUUID().toString())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"toPhone\":\"9000000002\",\"amountPaise\":" + amount + "}")),
                400, "VALIDATION_FAILED")
                .andExpect(jsonPath("$.detail").value("amountPaise: must be a whole number (JSON integer)"));
    }

    @Test
    void wrongParameterTypeIs400() throws Exception {
        expectProblem(mockMvc.perform(get("/api/me/topups/abc").header(HttpHeaders.AUTHORIZATION, bearer(token))),
                400, "INVALID_PARAMETER");
    }

    @Test
    void wrongMethodIs405() throws Exception {
        expectProblem(mockMvc.perform(delete("/api/me/wallet").header(HttpHeaders.AUTHORIZATION, bearer(token))),
                405, "METHOD_NOT_ALLOWED")
                .andExpect(header().exists(HttpHeaders.ALLOW));
    }

    @Test
    void wrongContentTypeIs415() throws Exception {
        expectProblem(mockMvc.perform(post("/api/me/transfers").header(HttpHeaders.AUTHORIZATION, bearer(token))
                        .contentType(MediaType.TEXT_PLAIN).content("hi")),
                415, "UNSUPPORTED_MEDIA_TYPE");
    }

    @Test
    void unknownPathIs404() throws Exception {
        expectProblem(mockMvc.perform(get("/api/me/nope").header(HttpHeaders.AUTHORIZATION, bearer(token))),
                404, "NOT_FOUND");
    }

    @Test
    void bugIs500WithErrorIdAndNoInternals() throws Exception {
        expectProblem(mockMvc.perform(get("/test/boom").header(HttpHeaders.AUTHORIZATION, bearer(token))),
                500, "INTERNAL_ERROR")
                .andExpect(jsonPath("$.errorId").isNotEmpty())
                .andExpect(content().string(not(containsString("IllegalStateException"))))
                .andExpect(content().string(not(containsString(BoomController.FAKE_JWT))))
                .andExpect(content().string(not(containsString(BoomController.FAKE_PAN))));
    }

    @Test
    void validationErrorNamesTheFieldButNotTheValue() throws Exception {
        expectProblem(mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"12\",\"pin\":\"98765x\"}")),
                400, "VALIDATION_FAILED")
                .andExpect(content().string(not(containsString("98765x"))));
    }

    private static ResultActions expectProblem(ResultActions result, int status, String code) throws Exception {
        return result
                .andExpect(status().is(status))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
                .andExpect(jsonPath("$.status").value(status))
                .andExpect(jsonPath("$.title").isNotEmpty())
                .andExpect(jsonPath("$.code").value(code))
                .andExpect(noInternals());
    }

    private static ResultMatcher noInternals() {
        return r -> {
            String body = r.getResponse().getContentAsString();
            if (body.contains("\"trace\"") || body.contains("\"exception\"") || body.contains("at com.")
                    || body.contains("at org.")) {
                throw new AssertionError("Error body leaks internals: " + body);
            }
        };
    }
}
