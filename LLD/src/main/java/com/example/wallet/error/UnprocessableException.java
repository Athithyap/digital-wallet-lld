package com.example.wallet.error;

import java.util.Map;
import org.springframework.http.HttpStatus;

public class UnprocessableException extends ApiException {

    public UnprocessableException(String code, String message) {
        super(HttpStatus.UNPROCESSABLE_ENTITY, code, message);
    }

    /** @param properties extra JSON fields for the client, e.g. the limit that was exceeded */
    public UnprocessableException(String code, String message, Map<String, Object> properties) {
        super(HttpStatus.UNPROCESSABLE_ENTITY, code, message, properties, Map.of());
    }
}
