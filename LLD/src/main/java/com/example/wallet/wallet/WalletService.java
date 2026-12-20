package com.example.wallet.wallet;

import com.example.wallet.error.AccountNotAllowedException;
import com.example.wallet.user.AccountPolicy;
import com.example.wallet.user.User;
import com.example.wallet.user.UserRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class WalletService {

    private final UserRepository users;
    private final WalletRepository wallets;

    WalletService(UserRepository users, WalletRepository wallets) {
        this.users = users;
        this.wallets = wallets;
    }

    /** {@code userId} always comes from the verified token — there is no way to ask for someone else's. */
    @Transactional(readOnly = true)
    public WalletResponse getWallet(long userId) {
        User user = users.findById(userId).orElseThrow(AccountNotAllowedException::inactive);
        AccountPolicy.requireCanViewWallet(user);
        Wallet wallet = wallets.findByUserId(userId)
                .orElseThrow(() -> new IllegalStateException("User " + userId + " has no wallet"));
        return WalletResponse.from(wallet);
    }
}
