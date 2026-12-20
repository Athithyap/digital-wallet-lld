package com.example.wallet.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.wallet.IntegrationTest;
import com.example.wallet.TestUsers;
import com.example.wallet.TestUsers.TestUser;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;

class LoginTest extends IntegrationTest {

    @Test
    void correctPinReturnsBearerTokenThatWorks() throws Exception {
        attemptLogin(ASHA, SEED_PIN)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.expiresInSeconds").value(900))
                .andExpect(jsonPath("$.accessToken").isString());

        String token = login(ASHA, SEED_PIN);
        mockMvc.perform(get("/api/me/wallet").header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balancePaise").value(1_000_000));
    }

    @Test
    void wrongPinAndUnknownPhoneLookExactlyTheSame() throws Exception {
        TestUser user = TestUsers.active(jdbc, 0);

        String wrongPin = attemptLogin(user.phone(), user.wrongPin())
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"))
                .andReturn().getResponse().getContentAsString();
        String unknownPhone = attemptLogin("6999999999", "123456") // 6-prefix: never used by seeds (9) or TestUsers (7)
                .andExpect(status().isUnauthorized())
                .andReturn().getResponse().getContentAsString();

        assertThat(unknownPhone).isEqualTo(wrongPin);
    }

    @Test
    void inactiveUserWithCorrectPinIsRefused() throws Exception {
        attemptLogin(KABIR, SEED_PIN)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCOUNT_INACTIVE"))
                .andExpect(jsonPath("$.accessToken").doesNotExist());
    }

    @Test
    void inactiveStatusIsNotRevealedWithoutTheRightPin() throws Exception {
        TestUser inactive = TestUsers.create(jdbc, "VERIFIED", "INACTIVE", 0);

        attemptLogin(inactive.phone(), inactive.wrongPin())
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));
    }

    @Test
    void kycPendingUserCanLogIn() throws Exception {
        attemptLogin(MEERA, SEED_PIN).andExpect(status().isOk());
    }

    @Test
    void malformedRequestIsRejectedWithoutEchoingThePin() throws Exception {
        String body = attemptLogin("12345", "12ab")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.detail").value("phone: must be 10 digits; pin: must be 6 digits"))
                .andReturn().getResponse().getContentAsString();

        assertThat(body).doesNotContain("12ab");
    }

    @Test
    void fiveWrongPinsLockTheAccountEvenForTheRightPin() throws Exception {
        TestUser user = TestUsers.active(jdbc, 0);

        for (int i = 0; i < 5; i++) {
            attemptLogin(user.phone(), user.wrongPin()).andExpect(status().isUnauthorized());
        }

        attemptLogin(user.phone(), user.pin())
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value("TOO_MANY_ATTEMPTS"))
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER));
    }

    @Test
    void lockExpiresAndCorrectPinResetsTheCounter() throws Exception {
        TestUser user = TestUsers.active(jdbc, 0);
        for (int i = 0; i < 5; i++) {
            attemptLogin(user.phone(), user.wrongPin());
        }

        // Pretend the 15 minutes have passed.
        jdbc.update("UPDATE users SET locked_until = now() - interval '1 second' WHERE id = ?", user.id());

        attemptLogin(user.phone(), user.pin()).andExpect(status().isOk());
        assertThat(jdbc.queryForMap("SELECT failed_pin_attempts, locked_until FROM users WHERE id = ?", user.id()))
                .containsEntry("failed_pin_attempts", 0)
                .containsEntry("locked_until", null);
    }

    @Test
    void successfulLoginForgivesEarlierWrongPins() throws Exception {
        TestUser user = TestUsers.active(jdbc, 0);
        for (int i = 0; i < 4; i++) {
            attemptLogin(user.phone(), user.wrongPin());
        }
        attemptLogin(user.phone(), user.pin()).andExpect(status().isOk());

        // Counter is back to 0, so 4 more wrong PINs still don't lock.
        for (int i = 0; i < 4; i++) {
            attemptLogin(user.phone(), user.wrongPin()).andExpect(status().isUnauthorized());
        }
        attemptLogin(user.phone(), user.pin()).andExpect(status().isOk());
    }

    private ResultActions attemptLogin(String phone, String pin) throws Exception {
        return mockMvc.perform(post("/api/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .content(loginJson(phone, pin)));
    }
}
