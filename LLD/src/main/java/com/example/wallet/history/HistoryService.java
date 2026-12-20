package com.example.wallet.history;

import com.example.wallet.error.AccountNotAllowedException;
import com.example.wallet.error.BadRequestException;
import com.example.wallet.user.AccountPolicy;
import com.example.wallet.user.DisplayNames;
import com.example.wallet.user.User;
import com.example.wallet.user.UserRepository;
import com.example.wallet.wallet.Wallet;
import com.example.wallet.wallet.WalletRepository;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class HistoryService {

    static final int DEFAULT_LIMIT = 20;
    static final int MAX_LIMIT = 100;

    private final UserRepository users;
    private final WalletRepository wallets;
    private final HistoryRepository history;

    HistoryService(UserRepository users, WalletRepository wallets, HistoryRepository history) {
        this.users = users;
        this.wallets = wallets;
        this.history = history;
    }

    @Transactional(readOnly = true)
    public HistoryPage getHistory(long userId, String cursor, int limit) {
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new BadRequestException("INVALID_LIMIT", "limit must be between 1 and " + MAX_LIMIT);
        }
        long beforeId = HistoryCursor.decode(cursor);

        User user = users.findById(userId).orElseThrow(AccountNotAllowedException::inactive);
        AccountPolicy.requireCanViewWallet(user);
        Wallet wallet = wallets.findByUserId(userId)
                .orElseThrow(() -> new IllegalStateException("User " + userId + " has no wallet"));

        // Ask for one extra row: if it comes back, there is another page.
        List<HistoryRepository.Row> rows = history.findPage(wallet.getId(), beforeId, limit + 1);
        boolean hasMore = rows.size() > limit;
        List<HistoryRepository.Row> page = hasMore ? rows.subList(0, limit) : rows;

        List<HistoryItem> items = page.stream().map(HistoryService::toItem).toList();
        String nextCursor = hasMore ? HistoryCursor.encode(page.getLast().entryId()) : null;
        return new HistoryPage(items, nextCursor);
    }

    private static HistoryItem toItem(HistoryRepository.Row row) {
        boolean credit = row.amountPaise() > 0;
        return new HistoryItem(
                row.transactionId(),
                row.type(),
                credit ? "CREDIT" : "DEBIT",
                Math.abs(row.amountPaise()),
                row.balanceAfterPaise(),
                DisplayNames.shortName(row.counterpartyName()),
                row.createdAt().toInstant());
    }
}
