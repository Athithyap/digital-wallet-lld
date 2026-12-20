package com.example.wallet.auth;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.wallet.IntegrationTest;
import com.example.wallet.TestUsers;
import com.example.wallet.TestUsers.TestUser;
import com.example.wallet.error.AccountLockedException;
import com.example.wallet.error.InvalidCredentialsException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * An attacker fires many guesses at once, hoping they all get checked before the lock kicks in.
 * Because each attempt is counted atomically BEFORE the PIN check, exactly 5 get through.
 */
class LoginConcurrencyTest extends IntegrationTest {

    @Autowired
    AuthService authService;

    @Test
    void parallelGuessesGetExactlyFiveTries() throws Exception {
        TestUser user = TestUsers.active(jdbc, 0);
        int guesses = 20;
        CountDownLatch startTogether = new CountDownLatch(1);
        List<Future<String>> results = new ArrayList<>();

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < guesses; i++) {
                results.add(pool.submit(() -> {
                    startTogether.await();
                    try {
                        authService.login(user.phone(), user.wrongPin());
                        return "LOGGED_IN";
                    } catch (InvalidCredentialsException e) {
                        return "WRONG_PIN";      // the PIN was actually checked
                    } catch (AccountLockedException e) {
                        return "LOCKED";         // refused without checking the PIN
                    }
                }));
            }
            startTogether.countDown();
        }

        List<String> outcomes = new ArrayList<>();
        for (Future<String> f : results) {
            outcomes.add(f.get());
        }
        Map<String, Long> counts = outcomes.stream()
                .collect(Collectors.groupingBy(Function.identity(), Collectors.counting()));

        assertThat(counts).containsEntry("WRONG_PIN", 5L).containsEntry("LOCKED", 15L);
        assertThat(jdbc.queryForObject("SELECT failed_pin_attempts FROM users WHERE id = ?", Integer.class, user.id()))
                .isEqualTo(5);
    }
}
