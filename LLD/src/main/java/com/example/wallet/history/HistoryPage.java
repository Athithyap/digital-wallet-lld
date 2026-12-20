package com.example.wallet.history;

import java.util.List;

/** {@code nextCursor} is null on the last page. */
public record HistoryPage(List<HistoryItem> items, String nextCursor) {
}
