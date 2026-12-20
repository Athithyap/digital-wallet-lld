package com.example.wallet.wallet;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.wallet.IntegrationTest;
import com.example.wallet.TestUsers;
import com.example.wallet.TestUsers.TestUser;
import com.example.wallet.config.JwtProperties;
import com.nimbusds.jose.jwk.source.ImmutableSecret;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;

class WalletAccessTest extends IntegrationTest {

    @Autowired
    JwtEncoder appEncoder;

    @Autowired
    JwtProperties jwtProps;

    @Test
    void noTokenIsUnauthorized() throws Exception {
        mockMvc.perform(get("/api/me/wallet")).andExpect(status().isUnauthorized());
    }

    @Test
    void tokenSignedWithAnotherKeyIsRejected() throws Exception {
        TestUser victim = TestUsers.active(jdbc, 50_000);
        // Attacker crafts a token saying "I am the victim", signed with a key they made up.
        var attackerKey = new SecretKeySpec(
                "attacker-made-up-key-attacker-made-up-key".getBytes(StandardCharsets.UTF_8), "HmacSHA256");
        String forged = sign(new NimbusJwtEncoder(new ImmutableSecret<>(attackerKey)),
                victim.id(), Instant.now().plus(10, ChronoUnit.MINUTES));

        mockMvc.perform(get("/api/me/wallet").header(HttpHeaders.AUTHORIZATION, bearer(forged)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void expiredTokenIsRejected() throws Exception {
        TestUser user = TestUsers.active(jdbc, 0);
        // Past the 60s clock-skew allowance.
        String expired = sign(appEncoder, user.id(), Instant.now().minus(5, ChronoUnit.MINUTES));

        mockMvc.perform(get("/api/me/wallet").header(HttpHeaders.AUTHORIZATION, bearer(expired)))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void kycPendingUserCanViewTheirWallet() throws Exception {
        String token = login(MEERA, SEED_PIN);

        mockMvc.perform(get("/api/me/wallet").header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balancePaise").value(100_000))
                .andExpect(jsonPath("$.currency").value("INR"));
    }

    @Test
    void userDeactivatedAfterLoginIsBlockedOnTheNextRequest() throws Exception {
        TestUser user = TestUsers.active(jdbc, 10_000);
        String token = login(user.phone(), user.pin());

        jdbc.update("UPDATE users SET status = 'INACTIVE' WHERE id = ?", user.id());

        // The token is still valid for 15 minutes, but the DB check stops them now.
        mockMvc.perform(get("/api/me/wallet").header(HttpHeaders.AUTHORIZATION, bearer(token)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("ACCOUNT_INACTIVE"));
    }

    @Test
    void thereIsNoWayToAskForSomeoneElsesWallet() throws Exception {
        TestUser me = TestUsers.active(jdbc, 1_234);
        TestUser other = TestUsers.active(jdbc, 99_999);
        String myToken = login(me.phone(), me.pin());

        // Try the tricks that worked on {userid}/balance: extra params are simply ignored.
        mockMvc.perform(get("/api/me/wallet")
                        .param("userId", String.valueOf(other.id()))
                        .header(HttpHeaders.AUTHORIZATION, bearer(myToken)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.walletId").value(me.walletId()))
                .andExpect(jsonPath("$.balancePaise").value(1_234));
    }

    private String sign(JwtEncoder encoder, long userId, Instant expiresAt) {
        JwtClaimsSet claims = JwtClaimsSet.builder()
                .issuer(jwtProps.issuer())
                .subject(String.valueOf(userId))
                .issuedAt(expiresAt.minus(15, ChronoUnit.MINUTES))
                .expiresAt(expiresAt)
                .build();
        return encoder.encode(JwtEncoderParameters.from(JwsHeader.with(MacAlgorithm.HS256).build(), claims))
                .getTokenValue();
    }
}
