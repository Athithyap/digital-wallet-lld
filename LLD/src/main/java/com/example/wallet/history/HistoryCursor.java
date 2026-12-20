package com.example.wallet.history;

import com.example.wallet.error.BadRequestException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * The cursor is "where the last page stopped": the id of its last ledger entry.
 * Clients get it as an opaque string and must not build it themselves. The "v1:" prefix
 * lets us change the format later without breaking old cursors silently.
 *
 * <p>Opaque is not the same as secret: anyone can decode it. That's fine, because the
 * query always filters by the caller's own wallet, so a forged cursor can only skip
 * around inside your own history.
 */
final class HistoryCursor {

    private static final String PREFIX = "v1:";

    private HistoryCursor() {
    }

    static String encode(long lastEntryId) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString((PREFIX + lastEntryId).getBytes(StandardCharsets.UTF_8));
    }

    /** Returns the entry id to continue below, or Long.MAX_VALUE for the first page. */
    static long decode(String cursor) {
        if (cursor == null || cursor.isEmpty()) {
            return Long.MAX_VALUE;
        }
        try {
            String raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            if (!raw.startsWith(PREFIX)) {
                throw invalid();
            }
            long id = Long.parseLong(raw.substring(PREFIX.length()));
            if (id <= 0) {
                throw invalid();
            }
            return id;
        } catch (IllegalArgumentException e) { // bad Base64 or not a number
            throw invalid();
        }
    }

    private static BadRequestException invalid() {
        return new BadRequestException("INVALID_CURSOR", "cursor is not valid; use nextCursor from a previous page");
    }
}
