package com.example.wallet.transfer;

import com.example.wallet.auth.CurrentUser;
import com.example.wallet.error.IdempotencyHeaders;
import com.example.wallet.error.InsufficientFundsException;
import com.example.wallet.retry.TransientRetry;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/me")
class TransferController {

    private final TransferService transferService;
    private final TransientRetry retry;

    TransferController(TransferService transferService, TransientRetry retry) {
        this.transferService = transferService;
        this.retry = retry;
    }

    /**
     * A replay returns the SAME status code and body as the original, plus
     * {@code Idempotent-Replayed: true} so the client (and our logs) can tell.
     *
     * retry.run sits OUTSIDE send()'s @Transactional, so each attempt is a brand-new transaction.
     * It only retries a deadlock/serialization abort. "Insufficient funds" is a normal FAILED
     * result, not an exception, so it can never be retried.
     */
    @PostMapping("/transfers")
    ResponseEntity<TransferResponse> send(@AuthenticationPrincipal Jwt jwt,
                                          @RequestHeader(name = IdempotencyHeaders.KEY, required = false) String idempotencyKey,
                                          @Valid @RequestBody TransferRequest request) {
        String key = IdempotencyHeaders.requireValid(idempotencyKey);
        long me = CurrentUser.id(jwt);
        TransferResult result = retry.run(() -> transferService.send(me, request.toPhone(), request.amountPaise(), key));
        TransferResponse body = result.response();
        // The service has already COMMITTED the FAILED row; throwing here can't roll it back.
        if ("FAILED".equals(body.status())) {
            throw new InsufficientFundsException(body.transactionId(), result.replayed());
        }
        ResponseEntity.BodyBuilder response = ResponseEntity.status(HttpStatus.CREATED);
        if (result.replayed()) {
            response.header(IdempotencyHeaders.REPLAYED, "true");
        }
        return response.body(body);
    }
}
