package com.tomato.common;

import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.ErrorResponse;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

@RestControllerAdvice
public class GlobalErrorHandler {
    private static final Logger log = LoggerFactory.getLogger(GlobalErrorHandler.class);

    public static Map<String, Object> body(String code, String message) {
        return Map.of("error", Map.of("code", code, "message", message));
    }

    private static ResponseEntity<Object> reply(HttpStatus status, String code, String message) {
        // The type is set explicitly: a client of /track asks for text/event-stream, and without this
        // Spring cannot write the error and answers 500 with an empty body.
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(body(code, message));
    }

    @ExceptionHandler(ApiException.class)
    ResponseEntity<Object> api(ApiException e) {
        return reply(e.status, e.code, e.getMessage());
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<Object> invalid(MethodArgumentNotValidException e) {
        String message = e.getBindingResult().getFieldErrors().stream()
                .map(f -> f.getField() + " " + f.getDefaultMessage())
                .sorted()
                .reduce((a, b) -> a + "; " + b)
                .orElse("Invalid request");
        return reply(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", message);
    }

    @ExceptionHandler({HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class,
            MissingRequestHeaderException.class})
    ResponseEntity<Object> unreadable(Exception e) {
        return reply(HttpStatus.BAD_REQUEST, "BAD_REQUEST", "Malformed body, path value or missing header");
    }

    /** The client closed the connection, as every tracking page does in the end. There is nobody to answer. */
    @ExceptionHandler(AsyncRequestNotUsableException.class)
    void clientLeft() {}

    /** Postgres or Redis cannot be reached: not the caller's fault, and worth trying again. */
    @ExceptionHandler({DataAccessResourceFailureException.class, QueryTimeoutException.class,
            CannotCreateTransactionException.class})
    ResponseEntity<Object> unavailable(Exception e) {
        log.warn("A backing service is unavailable: {}", e.getMessage());
        return reply(HttpStatus.SERVICE_UNAVAILABLE, "UNAVAILABLE", "Temporarily unavailable, please retry");
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Object> other(Exception e) {
        // Spring's own errors (404, 405, 415) keep their status; anything else is our bug.
        if (e instanceof ErrorResponse er) {
            HttpStatus status = HttpStatus.valueOf(er.getStatusCode().value());
            return reply(status, status.name(), status.getReasonPhrase());
        }
        log.error("Unhandled error", e);
        return reply(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL", "Something went wrong");
    }
}
