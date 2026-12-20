package com.example.wallet.history;

import com.example.wallet.auth.CurrentUser;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/me")
class HistoryController {

    private final HistoryService historyService;

    HistoryController(HistoryService historyService) {
        this.historyService = historyService;
    }

    /** GET /api/me/history?limit=20&cursor=<nextCursor from previous page> */
    @GetMapping("/history")
    HistoryPage myHistory(@AuthenticationPrincipal Jwt jwt,
                          @RequestParam(required = false) String cursor,
                          @RequestParam(defaultValue = "" + HistoryService.DEFAULT_LIMIT) int limit) {
        return historyService.getHistory(CurrentUser.id(jwt), cursor, limit);
    }
}
