package com.example.wallet.history;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.wallet.IntegrationTest;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Transactional;

/**
 * Proves the history query uses ix_ledger_wallet_id and never sorts, by running EXPLAIN on
 * the exact SQL the app uses (HistoryRepository.PAGE_SQL).
 *
 * On a near-empty table Postgres reads the whole table anyway (it's cheaper than an index),
 * so we first load a realistic-ish spread: 50,000 entries across 200 wallets, then ANALYZE
 * so the planner has statistics. Everything is rolled back after the test (@Transactional).
 *
 * The plans are printed to the test output: look for "Index Scan using ix_ledger_wallet_id".
 */
@Transactional
class HistoryQueryPlanTest extends IntegrationTest {

    private static final int WALLETS = 200;
    private static final int ENTRIES = 50_000;
    private static final int PAGE = 20;

    @Autowired
    JdbcClient jdbcClient;

    private long walletId;

    @BeforeEach
    void loadBulkData() {
        jdbc.update("""
                INSERT INTO users (name, phone, pin_hash, kyc_status, status)
                SELECT 'Bulk User ' || g, '5' || lpad(g::text, 9, '0'), 'not-a-real-hash', 'VERIFIED', 'ACTIVE'
                FROM generate_series(1, ?) AS g""", WALLETS);
        jdbc.update("INSERT INTO wallets (user_id) SELECT id FROM users WHERE phone LIKE '5%'");
        jdbc.update("""
                WITH bulk AS (
                    SELECT w.id AS wallet_id, w.user_id, row_number() OVER (ORDER BY w.id) - 1 AS n
                    FROM wallets w JOIN users u ON u.id = w.user_id
                    WHERE u.phone LIKE '5%'
                ),
                txns AS (
                    INSERT INTO transactions (type, status, to_wallet_id, amount_paise, initiated_by,
                                              idempotency_key, request_hash, completed_at)
                    SELECT 'TOPUP', 'SUCCESS', b.wallet_id, 100, b.user_id, 'bulk-' || g, repeat('0', 64), now()
                    FROM generate_series(0, ? - 1) AS g
                    JOIN bulk b ON b.n = g % ?
                    RETURNING id, to_wallet_id, amount_paise
                )
                INSERT INTO ledger_entries (transaction_id, wallet_id, amount_paise, balance_after_paise)
                SELECT id, to_wallet_id, amount_paise, amount_paise FROM txns""", ENTRIES, WALLETS);
        for (String table : List.of("users", "wallets", "transactions", "ledger_entries")) {
            jdbc.execute("ANALYZE " + table);
        }
        walletId = jdbc.queryForObject(
                "SELECT min(w.id) FROM wallets w JOIN users u ON u.id = w.user_id WHERE u.phone LIKE '5%'",
                Long.class);
    }

    @Test
    void firstPageUsesTheIndexAndDoesNotSort() {
        List<String> plan = explain(Long.MAX_VALUE);

        assertUsesIndexWithoutSort(plan);
    }

    @Test
    void laterPageJumpsStraightToTheCursor() {
        long cursor = jdbc.queryForObject(
                "SELECT id FROM ledger_entries WHERE wallet_id = ? ORDER BY id DESC OFFSET 100 LIMIT 1",
                Long.class, walletId);

        List<String> plan = explain(cursor);

        assertUsesIndexWithoutSort(plan);
        // Both the wallet and the cursor are used to seek inside the index, not filtered afterwards.
        assertThat(String.join("\n", plan)).containsPattern("Index Cond: \\(\\(wallet_id = [^)]+\\) AND \\(id < [^)]+\\)\\)");
    }

    private List<String> explain(long beforeId) {
        List<String> plan = jdbcClient.sql("EXPLAIN (ANALYZE, BUFFERS) " + HistoryRepository.PAGE_SQL)
                .param("walletId", walletId)
                .param("beforeId", beforeId)
                .param("limit", PAGE + 1)
                .query(String.class)
                .list();
        System.out.println("---- history query plan (beforeId=" + beforeId + ") ----");
        plan.forEach(System.out::println);
        return plan;
    }

    private static void assertUsesIndexWithoutSort(List<String> plan) {
        String text = String.join("\n", plan);
        // Bound bigint values print as '123'::bigint, so the patterns match any value, not just digits.
        assertThat(text).containsPattern("Index Scan (Backward )?using ix_ledger_wallet_id on ledger_entries");
        assertThat(text).doesNotContain("Seq Scan on ledger_entries");
        assertThat(plan).noneMatch(line -> line.trim().replaceFirst("^->\\s*", "").startsWith("Sort"));
    }
}
