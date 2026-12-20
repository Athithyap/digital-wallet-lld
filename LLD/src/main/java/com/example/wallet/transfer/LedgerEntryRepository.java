package com.example.wallet.transfer;

import java.util.Optional;
import org.springframework.data.jpa.repository.JpaRepository;

public interface LedgerEntryRepository extends JpaRepository<LedgerEntry, Long> {

    /** Backed by the unique index uk_ledger_transaction_wallet. */
    Optional<LedgerEntry> findByTransactionIdAndWalletId(Long transactionId, Long walletId);
}
