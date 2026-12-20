package com.example.wallet.user;

import java.time.Instant;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

public interface UserRepository extends JpaRepository<User, Long> {

    Optional<User> findByPhone(String phone);

    /**
     * Reserves one PIN attempt <b>before</b> the PIN is checked, in a single atomic UPDATE.
     * Returns 1 if the attempt is allowed, 0 if the account is locked.
     *
     * <p>Why count first: if we checked the PIN and then did "read counter, add 1, save",
     * 20 parallel guesses would all read 0 and all be allowed. Here Postgres serializes the
     * UPDATEs on the row, so only {@code max} attempts can ever get through per lockout window.
     * A correct PIN then resets the counter ({@link #clearPinAttempts}).
     *
     * <p>Invariant: locked_until IS NULL ⇔ failed_pin_attempts &lt; max. If the lock has
     * expired, this attempt counts as attempt 1 of a new window.
     * CASTs are needed so Postgres knows the parameter types inside CASE.
     */
    @Modifying
    @Transactional
    @Query(value = """
            UPDATE users
            SET failed_pin_attempts =
                    CASE WHEN locked_until <= CAST(:now AS timestamptz) THEN 1
                         ELSE failed_pin_attempts + 1 END,
                locked_until =
                    CASE WHEN (CASE WHEN locked_until <= CAST(:now AS timestamptz) THEN 1
                                    ELSE failed_pin_attempts + 1 END) >= CAST(:max AS integer)
                         THEN CAST(:lockUntil AS timestamptz)
                         ELSE NULL END
            WHERE id = :id
              AND (locked_until IS NULL OR locked_until <= CAST(:now AS timestamptz))
            """, nativeQuery = true)
    int reservePinAttempt(@Param("id") long id,
                          @Param("now") Instant now,
                          @Param("max") int maxFailedAttempts,
                          @Param("lockUntil") Instant lockUntil);

    @Modifying
    @Transactional
    @Query(value = "UPDATE users SET failed_pin_attempts = 0, locked_until = NULL WHERE id = :id",
            nativeQuery = true)
    void clearPinAttempts(@Param("id") long id);
}
