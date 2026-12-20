package com.example.wallet.wallet;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.wallet.IntegrationTest;
import com.example.wallet.TestUsers;
import com.example.wallet.TestUsers.TestUser;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * Shows the bug in the original "GET {userid}/balance" design, using a copy of that
 * endpoint that exists ONLY in this test. The attacker has a perfectly valid login —
 * authentication works — but the endpoint trusts the id in the URL (no authorization).
 * This is called IDOR: Insecure Direct Object Reference.
 */
@Import(IdorDemoTest.VulnerableEndpointConfig.class)
class IdorDemoTest extends IntegrationTest {

    @Test
    void originalDesignLetsAnyLoggedInUserReadAnyBalance() throws Exception {
        TestUser victim = TestUsers.active(jdbc, 777_00);
        TestUser attacker = TestUsers.active(jdbc, 0);
        String attackerToken = login(attacker.phone(), attacker.pin());

        // Attacker just puts the victim's id in the URL.
        mockMvc.perform(get("/demo/vulnerable/{userId}/balance", victim.id())
                        .header(HttpHeaders.AUTHORIZATION, bearer(attackerToken)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.balancePaise").value(777_00));   // leaked
    }

    @Test
    void fixedDesignOnlyEverReturnsTheCallersOwnWallet() throws Exception {
        TestUser victim = TestUsers.active(jdbc, 777_00);
        TestUser attacker = TestUsers.active(jdbc, 0);
        String attackerToken = login(attacker.phone(), attacker.pin());

        mockMvc.perform(get("/api/me/wallet").header(HttpHeaders.AUTHORIZATION, bearer(attackerToken)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.walletId").value(attacker.walletId()))
                .andExpect(jsonPath("$.balancePaise").value(0));
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class VulnerableEndpointConfig {
        @Bean
        VulnerableBalanceController vulnerableBalanceController(WalletRepository wallets) {
            return new VulnerableBalanceController(wallets);
        }
    }

    /** DO NOT COPY. The original design: whose balance is decided by the URL. */
    @RestController
    static class VulnerableBalanceController {
        private final WalletRepository wallets;

        VulnerableBalanceController(WalletRepository wallets) {
            this.wallets = wallets;
        }

        @GetMapping("/demo/vulnerable/{userId}/balance")
        WalletResponse balance(@PathVariable long userId) {
            return WalletResponse.from(wallets.findByUserId(userId).orElseThrow());
        }
    }
}
