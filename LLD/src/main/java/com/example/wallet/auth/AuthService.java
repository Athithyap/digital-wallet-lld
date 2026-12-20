package com.example.wallet.auth;

import com.example.wallet.config.AuthProperties;
import com.example.wallet.error.AccountLockedException;
import com.example.wallet.error.AccountNotAllowedException;
import com.example.wallet.error.InvalidCredentialsException;
import com.example.wallet.user.User;
import com.example.wallet.user.UserRepository;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

/**
 * Phone + PIN login. Deliberately NOT @Transactional: bcrypt is slow on purpose, and we
 * don't want to hold a pooled DB connection while it runs. Each repository call commits
 * on its own.
 */
@Service
public class AuthService {

    private final UserRepository users;
    private final PasswordEncoder pinEncoder;
    private final TokenService tokens;
    private final AuthProperties props;
    private final Clock clock;

    /** Hash of a random value, used so "unknown phone" takes as long as "wrong PIN". */
    private final String dummyHash;

    AuthService(UserRepository users, PasswordEncoder pinEncoder, TokenService tokens,
                AuthProperties props, Clock clock) {
        this.users = users;
        this.pinEncoder = pinEncoder;
        this.tokens = tokens;
        this.props = props;
        this.clock = clock;
        this.dummyHash = pinEncoder.encode(UUID.randomUUID().toString());
    }

    public LoginResponse login(String phone, String pin) {
        Optional<User> found = users.findByPhone(phone);
        if (found.isEmpty()) {
            pinEncoder.matches(pin, dummyHash); // same work as a real check, result ignored
            throw new InvalidCredentialsException();
        }
        User user = found.get();

        // 1. Count this attempt first (atomic). Locked → don't even look at the PIN.
        Instant now = clock.instant();
        int reserved = users.reservePinAttempt(
                user.getId(), now, props.maxFailedAttempts(), now.plus(props.lockoutDuration()));
        if (reserved == 0) {
            throw new AccountLockedException(retryAfter(user.getId(), now));
        }

        // 2. Check the PIN. Wrong → the attempt stays counted.
        if (!pinEncoder.matches(pin, user.getPinHash())) {
            throw new InvalidCredentialsException();
        }

        // 3. Right PIN → forgive the attempts.
        users.clearPinAttempts(user.getId());

        // 4. Only now reveal account status, so it can't be probed without the PIN.
        if (!user.isActive()) {
            throw AccountNotAllowedException.inactive();
        }
        return tokens.issue(user);
    }

    private Duration retryAfter(long userId, Instant now) {
        Instant lockedUntil = users.findById(userId).map(User::getLockedUntil).orElse(null);
        if (lockedUntil == null || !lockedUntil.isAfter(now)) {
            return Duration.ofSeconds(1);
        }
        return Duration.between(now, lockedUntil);
    }
}
