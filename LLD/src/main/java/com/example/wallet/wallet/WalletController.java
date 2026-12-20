package com.example.wallet.wallet;

import com.example.wallet.auth.CurrentUser;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Note the path: /api/me/... — no user id anywhere a caller could change it. */
@RestController
@RequestMapping("/api/me")
class WalletController {

    private final WalletService walletService;

    WalletController(WalletService walletService) {
        this.walletService = walletService;
    }

    @GetMapping("/wallet")
    WalletResponse myWallet(@AuthenticationPrincipal Jwt jwt) {
        return walletService.getWallet(CurrentUser.id(jwt));
    }
}
