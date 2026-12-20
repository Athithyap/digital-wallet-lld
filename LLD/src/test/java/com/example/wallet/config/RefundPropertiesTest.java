package com.example.wallet.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class RefundPropertiesTest {

    private final RefundProperties props = new RefundProperties(true, Duration.ofSeconds(10), Duration.ofSeconds(30),
            Duration.ofSeconds(5), Duration.ofMinutes(10), 10);

    @Test
    void backoffDoublesFromBase() {
        assertThat(props.backoffAfter(1)).isEqualTo(Duration.ofSeconds(5));
        assertThat(props.backoffAfter(2)).isEqualTo(Duration.ofSeconds(10));
        assertThat(props.backoffAfter(3)).isEqualTo(Duration.ofSeconds(20));
    }

    @Test
    void backoffIsCappedAndNeverOverflows() {
        assertThat(props.backoffAfter(8)).isEqualTo(Duration.ofMinutes(10));   // 5s × 128 = 640s > 600s
        assertThat(props.backoffAfter(Integer.MAX_VALUE)).isEqualTo(Duration.ofMinutes(10));
    }

    @Test
    void rejectsNonsense() {
        assertThatThrownBy(() -> new RefundProperties(true, Duration.ofSeconds(10), Duration.ofSeconds(30),
                Duration.ofMinutes(10), Duration.ofSeconds(5), 10)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new RefundProperties(true, Duration.ofSeconds(10), Duration.ofSeconds(30),
                Duration.ofSeconds(5), Duration.ofMinutes(10), 0)).isInstanceOf(IllegalStateException.class);
    }
}
