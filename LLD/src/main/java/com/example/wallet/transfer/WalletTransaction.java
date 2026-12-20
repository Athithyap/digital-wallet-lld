package com.example.wallet.transfer;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

/**
 * A row in {@code transactions}: one request (transfer / top-up / seed), including failed ones.
 * Transfer rows are inserted with plain SQL (TransferService.claimKey, ON CONFLICT DO NOTHING)
 * and then loaded here to be completed.
 */
@Entity
@Table(name = "transactions")
public class WalletTransaction {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    private TransactionType type;

    @Enumerated(EnumType.STRING)
    private TransactionStatus status;

    private Long fromWalletId;
    private Long toWalletId;
    private long amountPaise;
    private Long initiatedBy;
    private String idempotencyKey;

    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(length = 64)
    private String requestHash;

    private String failureReason;
    private Instant createdAt;
    private Instant completedAt;

    protected WalletTransaction() {
        // for JPA
    }

    void markSucceeded(Instant at) {
        requirePending();
        status = TransactionStatus.SUCCESS;
        completedAt = at;
    }

    void markFailed(String reason, Instant at) {
        requirePending();
        status = TransactionStatus.FAILED;
        failureReason = reason;
        completedAt = at;
    }

    private void requirePending() {
        if (status != TransactionStatus.PENDING) {
            throw new IllegalStateException("Transaction " + id + " is already " + status);
        }
    }

    public Long getId() { return id; }
    public TransactionType getType() { return type; }
    public TransactionStatus getStatus() { return status; }
    public Long getFromWalletId() { return fromWalletId; }
    public Long getToWalletId() { return toWalletId; }
    public long getAmountPaise() { return amountPaise; }
    public String getRequestHash() { return requestHash; }
    public String getFailureReason() { return failureReason; }
    public Instant getCreatedAt() { return createdAt; }
}
