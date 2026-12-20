package com.example.wallet.notification;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/** Simulated push: writes the message to the log. Messages contain short names and amounts only. */
@Component
class LogNotifier implements Notifier {

    private static final Logger log = LoggerFactory.getLogger(LogNotifier.class);

    @Override
    public void send(long userId, String message) {
        log.info("PUSH user={} message=\"{}\"", userId, message);
    }
}
