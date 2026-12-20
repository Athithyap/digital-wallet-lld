package com.example.wallet.error;

import java.util.Map;
import org.springframework.http.HttpStatus;

/** Base for errors we expect and want to show the client with a stable {@code code}. */
public abstract class ApiException extends RuntimeException {

    private final HttpStatus status;
    private final String code;
    private final Map<String, Object> properties;
    private final Map<String, String> headers;

    protected ApiException(HttpStatus status, String code, String message) {
        this(status, code, message, Map.of(), Map.of());
    }

    /**
     * @param properties added to the ProblemDetail JSON (e.g. transactionId)
     * @param headers    added to the HTTP response (e.g. Retry-After, Idempotent-Replayed)
     */
    protected ApiException(HttpStatus status, String code, String message,
                           Map<String, Object> properties, Map<String, String> headers) {
        super(message);
        this.status = status;
        this.code = code;
        this.properties = Map.copyOf(properties);
        this.headers = Map.copyOf(headers);
    }

    public HttpStatus status() { return status; }
    public String code() { return code; }
    public Map<String, Object> properties() { return properties; }
    public Map<String, String> headers() { return headers; }
}
