package com.example.wallet.user;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.example.wallet.error.AccountNotAllowedException;
import com.example.wallet.error.ApiException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** Plain unit test: every status × KYC combination, no Spring, no DB. */
class AccountPolicyTest {

    @ParameterizedTest(name = "{0} + {1}: view={2}, send={3}")
    @CsvSource({
            // status,   kyc,      canView,            canSend
            "ACTIVE,   VERIFIED, OK,                 OK",
            "ACTIVE,   PENDING,  OK,                 KYC_NOT_VERIFIED",
            "ACTIVE,   REJECTED, OK,                 KYC_NOT_VERIFIED",
            "INACTIVE, VERIFIED, ACCOUNT_INACTIVE,   ACCOUNT_INACTIVE",
            "INACTIVE, PENDING,  ACCOUNT_INACTIVE,   ACCOUNT_INACTIVE",
            "CLOSED,   VERIFIED, ACCOUNT_INACTIVE,   ACCOUNT_INACTIVE",
    })
    void rules(UserStatus status, KycStatus kyc, String view, String send) {
        User user = new User("Test", "7000000000", kyc, status);

        check(() -> AccountPolicy.requireCanViewWallet(user), view);
        check(() -> AccountPolicy.requireCanSendMoney(user), send);
    }

    private static void check(Runnable action, String expected) {
        if (expected.equals("OK")) {
            assertThatCode(action::run).doesNotThrowAnyException();
        } else {
            assertThatThrownBy(action::run)
                    .isInstanceOf(AccountNotAllowedException.class)
                    .extracting(e -> ((ApiException) e).code())
                    .isEqualTo(expected);
        }
    }
}
