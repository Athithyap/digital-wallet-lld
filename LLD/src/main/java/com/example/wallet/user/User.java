package com.example.wallet.user;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;

/** Column names come from field names (camelCase → snake_case) via Spring Boot's naming strategy. */
@Entity
@Table(name = "users")
public class User {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    private String name;
    private String phone;
    private String email;
    private String pinHash;

    @Enumerated(EnumType.STRING)
    private KycStatus kycStatus;

    @Enumerated(EnumType.STRING)
    private UserStatus status;

    private int failedPinAttempts;
    private Instant lockedUntil;

    @Column(insertable = false, updatable = false)
    private Instant createdAt;

    protected User() {
        // for JPA
    }

    /** Package-private: there is no sign-up yet; used by unit tests. */
    User(String name, String phone, KycStatus kycStatus, UserStatus status) {
        this.name = name;
        this.phone = phone;
        this.kycStatus = kycStatus;
        this.status = status;
    }

    public boolean isActive() {
        return status == UserStatus.ACTIVE;
    }

    public Long getId() { return id; }
    public String getName() { return name; }
    public String getPhone() { return phone; }
    public String getPinHash() { return pinHash; }
    public KycStatus getKycStatus() { return kycStatus; }
    public UserStatus getStatus() { return status; }
    public int getFailedPinAttempts() { return failedPinAttempts; }
    public Instant getLockedUntil() { return lockedUntil; }
}
