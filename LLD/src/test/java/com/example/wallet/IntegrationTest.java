package com.example.wallet;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Base class for tests that need the full app + a real Postgres.
 * All subclasses with the same config share one Spring context (and so one container).
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import({TestcontainersConfiguration.class, TestDoubles.class})
public abstract class IntegrationTest {

    /** Fresh random values per test run — no secret ever lives in the repo. */
    protected static final String SEED_PIN = String.format("%06d", ThreadLocalRandom.current().nextInt(1_000_000));
    private static final String JWT_SECRET = "test-" + UUID.randomUUID() + UUID.randomUUID();

    // Seeded users (see db/seed/R__seed_dev_users.sql)
    protected static final String ASHA = "9000000001";   // verified, active
    protected static final String RAVI = "9000000002";   // verified, active
    protected static final String MEERA = "9000000003";  // KYC pending, active
    protected static final String KABIR = "9000000004";  // verified, INACTIVE

    @DynamicPropertySource
    static void testSecrets(DynamicPropertyRegistry registry) {
        registry.add("spring.flyway.placeholders.[seed_pin]", () -> SEED_PIN);
        registry.add("wallet.jwt.secret", () -> JWT_SECRET);
    }

    @Autowired
    protected JdbcTemplate jdbc;

    @Autowired
    protected MockMvc mockMvc;

    /** Logs in through the real endpoint and returns the access token. */
    protected String login(String phone, String pin) throws Exception {
        String body = mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(loginJson(phone, pin)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.accessToken");
    }

    protected static String loginJson(String phone, String pin) {
        return "{\"phone\":\"" + phone + "\",\"pin\":\"" + pin + "\"}";
    }

    protected static String bearer(String token) {
        return "Bearer " + token;
    }
}
