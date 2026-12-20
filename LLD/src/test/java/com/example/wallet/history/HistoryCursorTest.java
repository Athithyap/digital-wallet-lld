package com.example.wallet.history;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.wallet.error.ApiException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class HistoryCursorTest {

    @Test
    void roundTrips() {
        assertThat(HistoryCursor.decode(HistoryCursor.encode(12_345L))).isEqualTo(12_345L);
    }

    @Test
    void missingCursorMeansFirstPage() {
        assertThat(HistoryCursor.decode(null)).isEqualTo(Long.MAX_VALUE);
        assertThat(HistoryCursor.decode("")).isEqualTo(Long.MAX_VALUE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-a-cursor", "v1:abc", "v1:0", "v1:-5", "v2:10", "10"})
    void rejectsAnythingWeDidNotIssue(String raw) {
        String cursor = raw.equals("not-a-cursor") ? raw
                : Base64.getUrlEncoder().withoutPadding().encodeToString(raw.getBytes(StandardCharsets.UTF_8));

        assertThatThrownBy(() -> HistoryCursor.decode(cursor))
                .isInstanceOf(ApiException.class)
                .extracting(e -> ((ApiException) e).code())
                .isEqualTo("INVALID_CURSOR");
    }
}
