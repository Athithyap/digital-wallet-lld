package com.example.wallet.topup;

import com.example.wallet.auth.CurrentUser;
import com.example.wallet.error.IdempotencyHeaders;
import jakarta.validation.Valid;
import java.net.URI;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/me/topups")
class TopUpController {

    private final TopUpService topUps;

    TopUpController(TopUpService topUps) {
        this.topUps = topUps;
    }

    /**
     * 202 Accepted: we've recorded the request and started the payment. The result comes later;
     * poll the Location URL. Every call answers 202, a replay included; the body carries the
     * top-up's current status.
     */
    @PostMapping
    ResponseEntity<TopUpResponse> start(@AuthenticationPrincipal Jwt jwt,
                                        @RequestHeader(name = IdempotencyHeaders.KEY, required = false) String idempotencyKey,
                                        @Valid @RequestBody TopUpRequest request) {
        String key = IdempotencyHeaders.requireValid(idempotencyKey);
        TopUpResult result = topUps.start(CurrentUser.id(jwt), request.amountPaise(), key);
        ResponseEntity.BodyBuilder response = ResponseEntity.accepted()
                .location(URI.create("/api/me/topups/" + result.response().transactionId()));
        if (result.replayed()) {
            response.header(IdempotencyHeaders.REPLAYED, "true");
        }
        return response.body(result.response());
    }

    @GetMapping("/{id}")
    TopUpResponse get(@AuthenticationPrincipal Jwt jwt, @PathVariable long id) {
        return topUps.get(CurrentUser.id(jwt), id);
    }
}
