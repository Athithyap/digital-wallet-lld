package com.example.wallet.retry;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.wallet.config.RetryProperties;
import com.example.wallet.error.InsufficientFundsException;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;

/** Plain unit test: no Spring, no DB. */
class TransientRetryTest {

    private final TransientRetry retry = new TransientRetry(new RetryProperties(3, Duration.ZERO));
    private final AtomicInteger calls = new AtomicInteger();

    private static RuntimeException sqlError(String sqlState) {
        return new CannotAcquireLockException("db said no", new SQLException("x", sqlState));
    }

    @Test
    void deadlockIsRetriedAndTheSecondAttemptWins() {
        String result = retry.run(() -> {
            if (calls.incrementAndGet() == 1) {
                throw sqlError("40P01");
            }
            return "SUCCESS";
        });
        assertThat(result).isEqualTo("SUCCESS");
        assertThat(calls).hasValue(2);
    }

    @Test
    void givesUpAfterMaxAttempts() {
        assertThatThrownBy(() -> retry.run(() -> {
            calls.incrementAndGet();
            throw sqlError("40001");
        })).isInstanceOf(CannotAcquireLockException.class);
        assertThat(calls).hasValue(3);
    }

    /** Same Spring exception class as a deadlock: only the SQLSTATE tells them apart. */
    @Test
    void lockTimeoutIsNotRetried() {
        assertThatThrownBy(() -> retry.run(() -> {
            calls.incrementAndGet();
            throw sqlError("55P03");
        })).isInstanceOf(CannotAcquireLockException.class);
        assertThat(calls).hasValue(1);
    }

    @Test
    void insufficientFundsIsNeverRetried() {
        assertThatThrownBy(() -> retry.run(() -> {
            calls.incrementAndGet();
            throw new InsufficientFundsException(1L, false);
        })).isInstanceOf(InsufficientFundsException.class);
        assertThat(calls).hasValue(1);
    }

    @Test
    void aFailedBusinessResultIsReturnedNotRetried() {
        assertThat(retry.run(() -> {
            calls.incrementAndGet();
            return "FAILED";
        })).isEqualTo("FAILED");
        assertThat(calls).hasValue(1);
    }

    @Test
    void constraintViolationIsNotRetried() {
        assertThatThrownBy(() -> retry.run(() -> {
            calls.incrementAndGet();
            throw new DataIntegrityViolationException("dup", new SQLException("x", "23505"));
        })).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(calls).hasValue(1);
    }
}
