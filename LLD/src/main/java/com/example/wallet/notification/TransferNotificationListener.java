package com.example.wallet.notification;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

/**
 * Notifies both users about a transfer.
 *
 * <ul>
 *   <li>AFTER_COMMIT: runs only if the transfer's DB transaction committed. If it rolled back,
 *       the event is dropped, so nobody is told about money that never moved.</li>
 *   <li>@Async: runs on another (virtual) thread. The HTTP response doesn't wait for it, and the
 *       transfer never holds row locks or a DB connection while a push call is slow.</li>
 *   <li>Each recipient is tried separately; a failure is logged and swallowed. The transfer has
 *       already committed, so nothing here can undo it.</li>
 * </ul>
 *
 * What this does NOT guarantee: if the process dies after the commit but before (or during) this
 * method, the event lived only in memory and is gone. See DESIGN.md "Crash after commit".
 */
@Component
public class TransferNotificationListener {

    private static final Logger log = LoggerFactory.getLogger(TransferNotificationListener.class);

    private final Notifier notifier;

    TransferNotificationListener(Notifier notifier) {
        this.notifier = notifier;
    }

    @Async
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onTransferCompleted(TransferCompleted event) {
        String amount = Rupees.format(event.amountPaise());
        sendSafely(event, event.senderUserId(), "You sent " + amount + " to " + event.receiverName());
        sendSafely(event, event.receiverUserId(), "You received " + amount + " from " + event.senderName());
    }

    private void sendSafely(TransferCompleted event, long userId, String message) {
        try {
            notifier.send(userId, message);
        } catch (RuntimeException e) {
            // Ids and the exception type only: no message text, no stack trace with request data.
            log.warn("Notification failed transactionId={} userId={} error={}",
                    event.transactionId(), userId, e.getClass().getSimpleName());
        }
    }
}
