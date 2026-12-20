package com.example.wallet.transfer;

/** What the service returns: the response, and whether it is a replay of an earlier request. */
public record TransferResult(TransferResponse response, boolean replayed) {
}
