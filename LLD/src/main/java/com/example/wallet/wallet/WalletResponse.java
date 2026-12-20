package com.example.wallet.wallet;

public record WalletResponse(long walletId, long balancePaise, String currency) {

    static WalletResponse from(Wallet wallet) {
        return new WalletResponse(wallet.getId(), wallet.getBalancePaise(), wallet.getCurrency());
    }
}
