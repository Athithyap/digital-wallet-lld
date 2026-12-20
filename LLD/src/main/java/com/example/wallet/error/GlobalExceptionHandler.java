package com.example.wallet.error;

import com.fasterxml.jackson.databind.exc.MismatchedInputException;
import java.util.UUID;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotAcceptableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.WebRequest;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.mvc.method.annotation.ResponseEntityExceptionHandler;
import org.springframework.web.servlet.resource.NoResourceFoundException;

/**
 * Every error leaves the app in the same shape (RFC 7807 ProblemDetail, application/problem+json):
 * <pre>{ "type", "title", "status", "detail", "instance", "code", ...extra }</pre>
 *
 * Rules:
 * <ul>
 *   <li>{@code code} is stable and machine-readable; clients branch on it, not on {@code detail}.</li>
 *   <li>{@code detail} is written by us. Exception messages are NEVER passed through: they can
 *       contain SQL, input values (a PIN), or internal names.</li>
 *   <li>No stack traces in responses. Unexpected errors are logged in full on the server with an
 *       {@code errorId}, and only the errorId goes to the client.</li>
 * </ul>
 * Extending ResponseEntityExceptionHandler covers Spring MVC's own exceptions (bad JSON, wrong
 * method, unknown path…), which would otherwise use a different JSON shape.
 * 401/403 raised by Spring Security never reach here; SecurityProblemHandler writes those.
 */
@RestControllerAdvice
class GlobalExceptionHandler extends ResponseEntityExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    // ---------- our own, expected errors ----------

    @ExceptionHandler(ApiException.class)
    ResponseEntity<ProblemDetail> handleApi(ApiException ex) {
        ProblemDetail body = problem(ex.status(), ex.code(), ex.getMessage());
        ex.properties().forEach(body::setProperty);
        ResponseEntity.BodyBuilder response = ResponseEntity.status(ex.status());
        ex.headers().forEach((name, value) -> response.header(name, value));
        return response.body(body);
    }

    /** Lock wait timed out. The transaction rolled back, so nothing moved: safe to retry with the same key. */
    @ExceptionHandler(ConcurrencyFailureException.class)
    ResponseEntity<ProblemDetail> handleLockFailure(ConcurrencyFailureException ex) {
        log.warn("Gave up waiting for a lock: {}", ex.getClass().getSimpleName());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, "1")
                .body(problem(HttpStatus.SERVICE_UNAVAILABLE, ErrorCodes.TRY_AGAIN,
                        "The wallet is busy. Nothing was charged; retry with the same Idempotency-Key."));
    }

    /** Anything else is a bug: full details in OUR log, only an errorId for the client. */
    @ExceptionHandler(Exception.class)
    ResponseEntity<ProblemDetail> handleUnexpected(Exception ex) {
        String errorId = UUID.randomUUID().toString();
        log.error("Unexpected error errorId={}", errorId, ex);
        ProblemDetail body = problem(HttpStatus.INTERNAL_SERVER_ERROR, ErrorCodes.INTERNAL_ERROR,
                "Something went wrong on our side. Quote errorId if you contact support.");
        body.setProperty("errorId", errorId);
        return ResponseEntity.internalServerError().body(body);
    }

    // ---------- Spring MVC's own exceptions: same shape, our wording ----------

    @Override
    protected ResponseEntity<Object> handleMethodArgumentNotValid(MethodArgumentNotValidException ex,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        // Field name + message only. Never the rejected value (it could be a PIN).
        String detail = ex.getBindingResult().getFieldErrors().stream()
                .map(e -> e.getField() + ": " + e.getDefaultMessage())
                .sorted()
                .collect(Collectors.joining("; "));
        return ResponseEntity.badRequest().body(problem(HttpStatus.BAD_REQUEST, ErrorCodes.VALIDATION_FAILED, detail));
    }

    /**
     * Valid JSON, wrong type for a field (1.5 or "100" for amountPaise). Name the field, never the value.
     * Anything else unreadable (broken JSON, empty body) stays MALFORMED_REQUEST.
     */
    @Override
    protected ResponseEntity<Object> handleHttpMessageNotReadable(HttpMessageNotReadableException ex,
            HttpHeaders headers, HttpStatusCode status, WebRequest request) {
        if (ex.getCause() instanceof MismatchedInputException mismatch && !mismatch.getPath().isEmpty()) {
            String field = mismatch.getPath().stream()
                    .map(ref -> ref.getFieldName() != null ? ref.getFieldName() : "[" + ref.getIndex() + "]")
                    .collect(Collectors.joining("."));
            String expected = mismatch.getTargetType() != null
                    && (mismatch.getTargetType() == Long.class || mismatch.getTargetType() == long.class)
                    ? "must be a whole number (JSON integer)" : "has the wrong type";
            return ResponseEntity.badRequest()
                    .body(problem(HttpStatus.BAD_REQUEST, ErrorCodes.VALIDATION_FAILED, field + ": " + expected));
        }
        return super.handleHttpMessageNotReadable(ex, headers, status, request);
    }

    @Override
    protected ResponseEntity<Object> handleExceptionInternal(Exception ex, Object body, HttpHeaders headers,
            HttpStatusCode statusCode, WebRequest request) {
        HttpStatus status = HttpStatus.valueOf(statusCode.value());
        ProblemDetail pd = problem(status, codeFor(ex, status), detailFor(ex, status));
        return super.handleExceptionInternal(ex, pd, headers, statusCode, request);
    }

    private static String codeFor(Exception ex, HttpStatus status) {
        return switch (ex) {
            case HttpMessageNotReadableException e -> ErrorCodes.MALFORMED_REQUEST;
            case MethodArgumentTypeMismatchException e -> ErrorCodes.INVALID_PARAMETER;
            case MissingServletRequestParameterException e -> ErrorCodes.MISSING_PARAMETER;
            case MissingRequestHeaderException e -> ErrorCodes.MISSING_PARAMETER;
            case HttpRequestMethodNotSupportedException e -> ErrorCodes.METHOD_NOT_ALLOWED;
            case HttpMediaTypeNotSupportedException e -> ErrorCodes.UNSUPPORTED_MEDIA_TYPE;
            case HttpMediaTypeNotAcceptableException e -> ErrorCodes.NOT_ACCEPTABLE;
            case NoResourceFoundException e -> ErrorCodes.NOT_FOUND;
            default -> status.is5xxServerError() ? ErrorCodes.INTERNAL_ERROR : status.name();
        };
    }

    /** Fixed wording. Parameter NAMES are fine to echo; parameter VALUES are not. */
    private static String detailFor(Exception ex, HttpStatus status) {
        return switch (ex) {
            case HttpMessageNotReadableException e -> "Request body is missing or is not valid JSON";
            case MethodArgumentTypeMismatchException e -> "Parameter '" + e.getName() + "' has the wrong type";
            case MissingServletRequestParameterException e -> "Parameter '" + e.getParameterName() + "' is required";
            case MissingRequestHeaderException e -> "Header '" + e.getHeaderName() + "' is required";
            case HttpRequestMethodNotSupportedException e -> "Method " + e.getMethod() + " is not allowed here";
            case HttpMediaTypeNotSupportedException e -> "Send the body as application/json";
            case NoResourceFoundException e -> "No such endpoint";
            default -> status.getReasonPhrase();
        };
    }

    static ProblemDetail problem(HttpStatus status, String code, String detail) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, detail);
        pd.setTitle(status.getReasonPhrase());
        pd.setProperty("code", code);
        return pd;
    }
}
