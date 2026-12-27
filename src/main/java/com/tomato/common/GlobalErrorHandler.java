package com.tomato.common;

import java.sql.SQLException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import org.apache.tomcat.util.http.InvalidParameterException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import tools.jackson.core.JacksonException.Reference;
import tools.jackson.databind.exc.MismatchedInputException;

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
                .map(f -> snakeCase(f.getField()) + " " + f.getDefaultMessage())
                .sorted()
                .reduce((a, b) -> a + "; " + b)
                .orElse("Invalid request");
        return reply(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", message);
    }

    /** The name the client knows: restaurantId is restaurant_id in the JSON. */
    private static String snakeCase(String field) {
        return field.replaceAll("([A-Z])", "_$1").toLowerCase(Locale.ROOT);
    }

    /** Says which field is wrong, but never repeats what was sent. */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<Object> unreadable(HttpMessageNotReadableException e) {
        String message = "The body is missing or is not valid JSON";
        if (e.getCause() instanceof MismatchedInputException wrong) {
            String field = wrong.getPath().stream().map(Reference::getPropertyName).filter(Objects::nonNull)
                    .collect(Collectors.joining("."));
            Class<?> wanted = wrong.getTargetType();
            message = (field.isEmpty() ? "The body" : field) + (wanted != null && wanted.isEnum()
                    ? " must be one of " + Arrays.toString(wanted.getEnumConstants()) : " has the wrong type");
        }
        return reply(HttpStatus.BAD_REQUEST, "BAD_REQUEST", message);
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<Object> wrongType(MethodArgumentTypeMismatchException e) {
        return reply(HttpStatus.BAD_REQUEST, "BAD_REQUEST", e.getName() + " is not valid");
    }

    /** Tomcat 11 refuses a query string such as "?=1" when it is first read, and that is here. */
    @ExceptionHandler(InvalidParameterException.class)
    ResponseEntity<Object> brokenQuery() {
        return reply(HttpStatus.BAD_REQUEST, "BAD_REQUEST", "The query string is not valid");
    }

    /** Postgres cannot store this value, for example a name with a NUL character in it. */
    @ExceptionHandler(DataIntegrityViolationException.class)
    ResponseEntity<Object> cannotBeStored(DataIntegrityViolationException e) {
        boolean badValue = e.getMostSpecificCause() instanceof SQLException sql && sql.getSQLState() != null
                && sql.getSQLState().startsWith("22"); // the class "data exception" of the SQL standard
        return badValue ? reply(HttpStatus.BAD_REQUEST, "VALIDATION_FAILED", "A value contains characters that cannot be stored") : other(e);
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
            // Its headers matter: Allow names the methods that would work, Accept the types that can be read.
            return ResponseEntity.status(status).headers(er.getHeaders()).contentType(MediaType.APPLICATION_JSON)
                    .body(body(status.name(), status.getReasonPhrase()));
        }
        log.error("Unhandled error", e);
        return reply(HttpStatus.INTERNAL_SERVER_ERROR, "INTERNAL", "Something went wrong");
    }
}
