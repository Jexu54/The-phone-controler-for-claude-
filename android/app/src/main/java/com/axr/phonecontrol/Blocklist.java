package com.axr.phonecontrol;

import java.util.Locale;

/** Apps Claude may not see or touch. Matched against package id and app name. Edit to taste. */
final class Blocklist {
    private static final String[] WORDS = {
        // money
        "bank", "wallet", "payment", "paytm", "phonepe", "paisa", "gpay", "paypal", "bhim", "upi",
        "com.sbi.", "yono", "hdfc", "icici", "kotak", "axis.mobile", "com.dreamplug.androidapp",
        "mobikwik", "freecharge", "zerodha", "groww", "upstox", "binance", "coinbase", "crypto",
        // secrets
        "authenticator", "password", "bitwarden", "lastpass", "keepass",
        // purchases and permissions
        "com.android.vending", "packageinstaller", "permissioncontroller", "settings",
    };

    static boolean blocks(String packageName, String label) {
        String text = (packageName + " " + label).toLowerCase(Locale.ROOT);
        for (String word : WORDS) {
            if (text.contains(word)) return true;
        }
        return false;
    }
}
