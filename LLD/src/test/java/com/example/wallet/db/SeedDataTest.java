package com.example.wallet.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import com.example.wallet.IntegrationTest;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Checks the dev/test seed: 4 users with the right states, and balances backed by the ledger. */
class SeedDataTest extends IntegrationTest {

    @Test
    void seedsFourUsersWithExpectedStates() {
        List<Map<String, Object>> users = jdbc.queryForList("""
                SELECT u.phone, u.kyc_status, u.status, w.balance_paise
                FROM users u JOIN wallets w ON w.user_id = u.id
                WHERE u.phone LIKE '900000000_'
                ORDER BY u.phone""");

        assertThat(users).extracting(u -> u.get("phone"), u -> u.get("kyc_status"), u -> u.get("status"), u -> u.get("balance_paise"))
                .containsExactly(
                        tuple("9000000001", "VERIFIED", "ACTIVE", 1_000_000L),
                        tuple("9000000002", "VERIFIED", "ACTIVE", 500_000L),
                        tuple("9000000003", "PENDING", "ACTIVE", 100_000L),
                        tuple("9000000004", "VERIFIED", "INACTIVE", 200_000L));
    }

    @Test
    void everyWalletBalanceEqualsSumOfItsLedgerEntries() {
        Long mismatches = jdbc.queryForObject("""
                SELECT count(*) FROM wallets w
                WHERE w.balance_paise <> (SELECT COALESCE(SUM(l.amount_paise), 0)
                                          FROM ledger_entries l WHERE l.wallet_id = w.id)""", Long.class);

        assertThat(mismatches).isZero();
    }

    @Test
    void seedPinIsStoredAsBcryptHashAndVerifies() {
        Map<String, Object> row = jdbc.queryForMap("""
                SELECT pin_hash,
                       pin_hash = crypt(?, pin_hash) AS matches
                FROM users WHERE phone = ?""", SEED_PIN, ASHA);

        assertThat((String) row.get("pin_hash")).startsWith("$2a$10$");
        assertThat(row.get("matches")).isEqualTo(true);
    }
}
