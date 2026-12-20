package com.example.wallet.notification;

/** Sends a push message to a user. The real thing would call FCM/APNs; here it only logs. */
public interface Notifier {

    void send(long userId, String message);
}
