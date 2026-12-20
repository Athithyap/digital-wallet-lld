package com.example.wallet.history;

import java.time.OffsetDateTime;
import java.util.List;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Read-only history query with plain SQL (JdbcClient), because it is a joined, paged
 * read model, not an entity we load and change.
 */
@Repository
class HistoryRepository {

    /**
     * Keyset ("cursor") pagination: "the next N entries of MY wallet with id below the cursor".
     *
     * <ul>
     *   <li>One wallet's ledger already holds money sent (negative) and received (positive),
     *       so "sent and received together" needs no OR / UNION.</li>
     *   <li>Index ix_ledger_wallet_id (wallet_id, id DESC) matches the WHERE and the ORDER BY,
     *       so Postgres jumps to the cursor and reads N rows in order: no sort, no skipping.</li>
     *   <li>Only the other person's name is selected. Their phone never leaves the database.</li>
     *   <li>Counterparty wallet = "the side of the transaction that isn't me".
     *       NULL for TOPUP / SEED (no sender).</li>
     * </ul>
     *
     * Package-visible so the query-plan test EXPLAINs exactly this text.
     */
    static final String PAGE_SQL = """
            SELECT le.id                  AS entry_id,
                   le.transaction_id,
                   le.amount_paise,
                   le.balance_after_paise,
                   le.created_at,
                   t.type,
                   cu.name                AS counterparty_name
            FROM ledger_entries le
            JOIN transactions t ON t.id = le.transaction_id
            LEFT JOIN wallets cw
                   ON cw.id = CASE WHEN t.from_wallet_id = le.wallet_id THEN t.to_wallet_id
                                   ELSE t.from_wallet_id END
            LEFT JOIN users cu ON cu.id = cw.user_id
            WHERE le.wallet_id = :walletId
              AND le.id < :beforeId
            ORDER BY le.id DESC
            LIMIT :limit
            """;

    record Row(long entryId, long transactionId, long amountPaise, long balanceAfterPaise,
               OffsetDateTime createdAt, String type, String counterpartyName) {
    }

    private final JdbcClient jdbc;

    HistoryRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    List<Row> findPage(long walletId, long beforeId, int limit) {
        return jdbc.sql(PAGE_SQL)
                .param("walletId", walletId)
                .param("beforeId", beforeId)
                .param("limit", limit)
                .query((rs, n) -> new Row(
                        rs.getLong("entry_id"),
                        rs.getLong("transaction_id"),
                        rs.getLong("amount_paise"),
                        rs.getLong("balance_after_paise"),
                        rs.getObject("created_at", OffsetDateTime.class),
                        rs.getString("type"),
                        rs.getString("counterparty_name")))
                .list();
    }
}
