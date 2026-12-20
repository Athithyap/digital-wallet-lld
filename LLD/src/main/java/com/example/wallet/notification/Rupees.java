package com.example.wallet.notification;

/** Display only: 250050 paise → "₹2500.50". Money is stored and computed as paise everywhere else. */
final class Rupees {

    private Rupees() {
    }

    static String format(long paise) {
        return String.format("₹%d.%02d", paise / 100, Math.abs(paise % 100));
    }
}
