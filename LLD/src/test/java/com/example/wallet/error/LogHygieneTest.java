package com.example.wallet.error;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.example.wallet.IntegrationTest;
import com.example.testsupport.BoomController;
import com.example.wallet.TestUsers;
import com.example.wallet.TestUsers.TestUser;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;

/**
 * Drives the paths most likely to leak (good and bad logins, bad bodies, bad tokens, a crash) and
 * checks the captured console output. The PIN check uses digit boundaries; a random 6-digit
 * string could in theory also appear in unrelated log text, which would make this flaky.
 */
@ExtendWith(OutputCaptureExtension.class)
class LogHygieneTest extends IntegrationTest {

    @Test
    void pinTokenAndPanNeverReachTheLogs(CapturedOutput output) throws Exception {
        TestUser me = TestUsers.active(jdbc, 10_000);
        String token = login(me.phone(), me.pin());

        mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content(loginJson(me.phone(), me.wrongPin())));
        mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"phone\":\"12\",\"pin\":\"" + me.pin() + "\"}"));
        mockMvc.perform(post("/api/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"phone\":\"" + me.phone() + "\",\"pin\":\"" + me.pin()));   // broken JSON
        mockMvc.perform(post("/api/me/transfers").header(HttpHeaders.AUTHORIZATION, bearer(token))
                .header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON).content("{\"toPhone\":\"6000000000\",\"amountPaise\":100}"));
        mockMvc.perform(get("/api/me/wallet").header(HttpHeaders.AUTHORIZATION, bearer(token + "x")));
        mockMvc.perform(get("/test/boom").header(HttpHeaders.AUTHORIZATION, bearer(token)));

        String logs = output.getAll();
        assertThat(logs).doesNotContain(token);
        assertThat(logs).doesNotContainPattern(Pattern.compile("(?<!\\d)" + me.pin() + "(?!\\d)"));
        assertThat(logs).as("redacted by logback-spring.xml")
                .doesNotContain(BoomController.FAKE_JWT)
                .doesNotContain(BoomController.FAKE_PAN)
                .contains("[REDACTED]");
    }
}
