package com.example.wallet.wallet;

import jakarta.persistence.LockModeType;
import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

public interface WalletRepository extends JpaRepository<Wallet, Long> {

    Optional<Wallet> findByUserId(Long userId);

    /**
     * Just the id, NOT the entity. The transfer needs ids first (to decide lock order), and if
     * it loaded the Wallet entity here, a later locking query in the same transaction would hand
     * back that same cached object with its OLD balance (Hibernate doesn't refresh it).
     */
    @Query("select w.id from Wallet w where w.userId = :userId")
    Optional<Long> findIdByUserId(@Param("userId") Long userId);

    /**
     * SELECT ... FOR UPDATE (or FOR NO KEY UPDATE, depending on the Hibernate version): locks the row until our
     * transaction ends. Another transaction calling this for the same wallet WAITS here, then
     * reads the balance as it is after we committed. Wait time is capped by lock_timeout.
     */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select w from Wallet w where w.id = :id")
    Optional<Wallet> lockById(@Param("id") Long id);
}
