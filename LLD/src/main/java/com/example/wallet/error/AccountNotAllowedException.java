package com.example.wallet.error;

import org.springframework.http.HttpStatus;

public class AccountNotAllowedException extends ApiException {

    private AccountNotAllowedException(String code, String message) {
        super(HttpStatus.FORBIDDEN, code, message);
    }

    public static AccountNotAllowedException inactive() {
        return new AccountNotAllowedException("ACCOUNT_INACTIVE", "This account is not active");
    }

    public static AccountNotAllowedException kycNotVerified() {
        return new AccountNotAllowedException("KYC_NOT_VERIFIED", "Complete KYC to send money");
    }

    public static AccountNotAllowedException receiverNotAllowed() {
        return new AccountNotAllowedException("RECEIVER_NOT_ALLOWED", "This user can't receive money right now");
    }
}
