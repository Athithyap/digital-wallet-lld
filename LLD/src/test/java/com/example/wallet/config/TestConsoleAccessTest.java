package com.example.wallet.config;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.forwardedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.example.wallet.IntegrationTest;
import org.junit.jupiter.api.Test;

/** The manual test console loads without a token; nothing else becomes public because of it. */
class TestConsoleAccessTest extends IntegrationTest {

    @Test
    void consolePageLoadsWithoutAToken() throws Exception {
        mockMvc.perform(get("/index.html"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Wallet test console")));
    }

    @Test
    void rootForwardsToTheConsole() throws Exception {
        mockMvc.perform(get("/"))
                .andExpect(status().isOk())
                .andExpect(forwardedUrl("index.html"));
    }

    @Test
    void otherPathsStillNeedAToken() throws Exception {
        mockMvc.perform(get("/other.html"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        mockMvc.perform(get("/api/me/wallet"))
                .andExpect(status().isUnauthorized());
        mockMvc.perform(post("/index.html"))   // only GET is opened
                .andExpect(status().isUnauthorized());
    }

    @Test
    void consoleKeepsTheTokenOutOfBrowserStorage() throws Exception {
        String page = mockMvc.perform(get("/index.html")).andReturn().getResponse().getContentAsString();
        org.assertj.core.api.Assertions.assertThat(page)
                .doesNotContain("localStorage.", "sessionStorage.", "document.cookie");
    }
}
