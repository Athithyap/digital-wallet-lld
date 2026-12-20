package com.example.wallet.transfer;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface WalletTransactionRepository extends JpaRepository<WalletTransaction, Long> {

    /** Backed by the unique index uk_transactions_idempotency, so this is an index lookup. */
    Optional<WalletTransaction> findByInitiatedByAndIdempotencyKey(Long initiatedBy, String idempotencyKey);
}
