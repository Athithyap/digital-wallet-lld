package com.example.wallet.error;

/** Codes for errors that don't come from our own ApiException subclasses. */
final class ErrorCodes {

    static final String VALIDATION_FAILED = "VALIDATION_FAILED";
    static final String MALFORMED_REQUEST = "MALFORMED_REQUEST";
    static final String INVALID_PARAMETER = "INVALID_PARAMETER";
    static final String MISSING_PARAMETER = "MISSING_PARAMETER";
    static final String METHOD_NOT_ALLOWED = "METHOD_NOT_ALLOWED";
    static final String UNSUPPORTED_MEDIA_TYPE = "UNSUPPORTED_MEDIA_TYPE";
    static final String NOT_ACCEPTABLE = "NOT_ACCEPTABLE";
    static final String NOT_FOUND = "NOT_FOUND";
    static final String UNAUTHENTICATED = "UNAUTHENTICATED";
    static final String INVALID_TOKEN = "INVALID_TOKEN";
    static final String FORBIDDEN = "FORBIDDEN";
    static final String TRY_AGAIN = "TRY_AGAIN";
    static final String INTERNAL_ERROR = "INTERNAL_ERROR";

    private ErrorCodes() {
    }
}
