package com.example.wallet.transfer;

import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/** One wallet's balance change. Signed: negative = money out, positive = money in. Never updated. */
@Entity
@Table(name = "ledger_entries")
public class LedgerEntry {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private Long transactionId;
    private Long walletId;
    private long amountPaise;
    private long balanceAfterPaise;
    private Instant createdAt;

    protected LedgerEntry() {
        // for JPA
    }

    public LedgerEntry(long transactionId, long walletId, long amountPaise, long balanceAfterPaise, Instant createdAt) {
        this.transactionId = transactionId;
        this.walletId = walletId;
        this.amountPaise = amountPaise;
        this.balanceAfterPaise = balanceAfterPaise;
        this.createdAt = createdAt;
    }

    public Long getId() { return id; }
    public long getBalanceAfterPaise() { return balanceAfterPaise; }
}
