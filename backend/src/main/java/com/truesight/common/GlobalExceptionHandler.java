package com.truesight.common;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.support.MissingServletRequestPartException;
import org.springframework.web.servlet.resource.NoResourceFoundException;

import java.util.Map;
import java.util.stream.Collectors;

/**
 * The one place every error in the backend is turned into a response.
 *
 * <p>Spring calls these methods whenever an endpoint throws. Each one picks the HTTP status and a message a person
 * can read, and sends it as an {@link ApiError}. Endpoints never catch errors just to build a response.
 *
 * <p>A new kind of error that needs its own status and message gets its own method here, not a try/catch in an
 * endpoint.
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    /** Our own errors, thrown on purpose with {@link ApiException}. */
    @ExceptionHandler(ApiException.class)
    ResponseEntity<ApiError> handle(ApiException e) {
        return respond(e.status(), e.getMessage());
    }

    /** A request field broke a rule such as @NotBlank or @Size. Lists every broken rule. */
    @ExceptionHandler(MethodArgumentNotValidException.class)
    ResponseEntity<ApiError> handle(MethodArgumentNotValidException e) {
        String message = e.getBindingResult().getFieldErrors().stream()
                .map(error -> error.getField() + " " + error.getDefaultMessage())
                .collect(Collectors.joining("; "));
        return respond(HttpStatus.BAD_REQUEST, message.isEmpty() ? "The request is not valid." : message);
    }

    /** The body was not valid JSON, or had the wrong shape. */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    ResponseEntity<ApiError> handle(HttpMessageNotReadableException e) {
        return respond(HttpStatus.BAD_REQUEST, "The request body could not be read.");
    }

    /** A value in the address of the wrong kind, such as {@code /api/portfolios/abc} where a number belongs. */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ResponseEntity<ApiError> handle(MethodArgumentTypeMismatchException e) {
        return respond(HttpStatus.BAD_REQUEST, "The request is not valid.");
    }

    /** A required parameter, such as {@code ?decision=}, is missing. */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    ResponseEntity<ApiError> handle(MissingServletRequestParameterException e) {
        return respond(HttpStatus.BAD_REQUEST, "The request is missing " + e.getParameterName() + ".");
    }

    /** An upload sent without its file. */
    @ExceptionHandler(MissingServletRequestPartException.class)
    ResponseEntity<ApiError> handle(MissingServletRequestPartException e) {
        return respond(HttpStatus.BAD_REQUEST, "Choose a file to upload.");
    }

    /** What a user is told when two requests at the same moment both try to save the same unique value. */
    private static final Map<String, String> UNIQUE_RULES = Map.of(
            "users_email_key", "This email is already registered.",
            "portfolios_user_id_name_key", "You already have a portfolio with this name.");

    /**
     * Two requests at the same moment both passed the service's own check, and the database refused the second, for
     * example two sign-ups with one email: a 409, as the service would have said. Any other broken database rule is a
     * bug, and is treated as one.
     */
    @ExceptionHandler(DataIntegrityViolationException.class)
    ResponseEntity<ApiError> handle(DataIntegrityViolationException e) {
        Throwable cause = e;
        while (cause != null && !(cause instanceof ConstraintViolationException)) cause = cause.getCause();
        if (cause instanceof ConstraintViolationException violation && "23505".equals(violation.getSQLState())) {
            String rule = violation.getConstraintName() == null ? "" : violation.getConstraintName();
            return respond(HttpStatus.CONFLICT, UNIQUE_RULES.getOrDefault(rule,
                    "This was changed at the same moment by another request. Please refresh and try again."));
        }
        return handle((Exception) e);
    }

    /** An upload over the size limit in application.yml. */
    @ExceptionHandler(MaxUploadSizeExceededException.class)
    ResponseEntity<ApiError> handle(MaxUploadSizeExceededException e) {
        return respond(HttpStatus.CONTENT_TOO_LARGE, "The file is too large.");
    }

    /** An address that does not exist. */
    @ExceptionHandler(NoResourceFoundException.class)
    ResponseEntity<ApiError> handle(NoResourceFoundException e) {
        return respond(HttpStatus.NOT_FOUND, "Not found.");
    }

    /** A real address, called the wrong way, e.g. DELETE on an address that only allows GET. */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    ResponseEntity<ApiError> handle(HttpRequestMethodNotSupportedException e) {
        return respond(HttpStatus.METHOD_NOT_ALLOWED, "This action is not allowed here.");
    }

    /**
     * Anything else is a bug. The details go to the log for us to read; the user gets a plain message, because error
     * details can reveal how the system works inside.
     */
    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiError> handle(Exception e) {
        log.error("Unexpected error", e);
        return respond(HttpStatus.INTERNAL_SERVER_ERROR, "Something went wrong. Please try again.");
    }

    private static ResponseEntity<ApiError> respond(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(new ApiError(message));
    }
}
