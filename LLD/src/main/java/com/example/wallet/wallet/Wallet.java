package com.example.wallet.wallet;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

@Entity
@Table(name = "wallets")
public class Wallet {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /** Plain id, not a @OneToOne: keeps loading predictable (no lazy-loading surprises). */
    private Long userId;

    private long balancePaise;

    /** Column is CHAR(3); tell Hibernate so ddl-auto=validate doesn't expect VARCHAR. */
    @JdbcTypeCode(SqlTypes.CHAR)
    @Column(length = 3)
    private String currency;

    private Instant updatedAt;

    protected Wallet() {
        // for JPA
    }

    /**
     * Only call these on a wallet loaded with {@link WalletRepository#lockById} in the CURRENT
     * transaction. The row lock is what makes "read balance, then change it" safe: nobody else
     * can read-for-update or write this row until we commit.
     */
    public void debit(long amountPaise, Instant at) {
        if (amountPaise <= 0) {
            throw new IllegalArgumentException("amount must be positive");
        }
        if (amountPaise > balancePaise) {
            throw new IllegalStateException("debit larger than balance; caller must check first");
        }
        balancePaise -= amountPaise;
        updatedAt = at;
    }

    public void credit(long amountPaise, Instant at) {
        if (amountPaise <= 0) {
            throw new IllegalArgumentException("amount must be positive");
        }
        balancePaise = Math.addExact(balancePaise, amountPaise);
        updatedAt = at;
    }

    public Long getId() { return id; }
    public Long getUserId() { return userId; }
    public long getBalancePaise() { return balancePaise; }
    public String getCurrency() { return currency; }
    public Instant getUpdatedAt() { return updatedAt; }
}
