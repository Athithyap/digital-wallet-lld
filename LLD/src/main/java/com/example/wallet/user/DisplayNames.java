package com.example.wallet.user;

/**
 * What we show about the other person in your history: "Ravi Kumar" → "Ravi K.".
 * Enough to recognise who it was, without handing out their full name. Never their phone.
 */
public final class DisplayNames {

    private DisplayNames() {
    }

    public static String shortName(String fullName) {
        if (fullName == null || fullName.isBlank()) {
            return null;
        }
        String[] parts = fullName.trim().split("\\s+");
        if (parts.length == 1) {
            return parts[0];
        }
        return parts[0] + " " + parts[parts.length - 1].charAt(0) + ".";
    }
}
