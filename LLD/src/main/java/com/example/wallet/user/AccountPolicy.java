package com.example.wallet.user;

import com.example.wallet.error.AccountNotAllowedException;

/**
 * Who may do what. One place, so the rules can't drift between endpoints.
 *
 * <ul>
 *   <li>View wallet / history: account must be ACTIVE (any KYC status).</li>
 *   <li>Send money: ACTIVE and KYC VERIFIED.</li>
 * </ul>
 *
 * Always called with a User freshly loaded from the DB, never with claims from the token,
 * so deactivating a user or revoking KYC takes effect on their very next request.
 */
public final class AccountPolicy {

    private AccountPolicy() {
    }

    public static void requireCanViewWallet(User user) {
        if (!user.isActive()) {
            throw AccountNotAllowedException.inactive();
        }
    }

    /**
     * Top-up needs an ACTIVE account only. Assumption, not checked against RBI rules: a KYC-pending
     * (minimum-KYC) wallet may still load money, with lower limits that we don't model. TODO(verify)
     */
    public static void requireCanTopUp(User user) {
        requireCanViewWallet(user);
    }

    /** Enforced by the transfer endpoint (step 3). */
    public static void requireCanSendMoney(User user) {
        requireCanViewWallet(user);
        if (user.getKycStatus() != KycStatus.VERIFIED) {
            throw AccountNotAllowedException.kycNotVerified();
        }
    }
}
