
package com.socialhub.common;

import com.socialhub.response.ApiResponse;
import com.socialhub.response.ViApiMessages;
import jakarta.validation.ConstraintViolationException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.server.ResponseStatusException;
import java.sql.SQLException;
import java.util.UUID;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.stream.Collectors;

@RestControllerAdvice
public class ErrorHandler {
    private static final Logger log = LoggerFactory.getLogger(ErrorHandler.class);

    private static String origin(Throwable ex) {
        for (StackTraceElement frame : ex.getStackTrace()) {
            if (frame.getClassName().startsWith("com.socialhub.")) {
                return frame.toString();
            }
        }
        return ex.getClass().getSimpleName();
    }

    private static String sqlDetails(Throwable ex) {
        String state = "unknown";
        String constraint = "unknown";
        Throwable current = ex;
        for (int i = 0; current != null && i < 20; i++, current = current.getCause()) {
            if (current instanceof SQLException sql && sql.getSQLState() != null) {
                state = sql.getSQLState();
            }
            if (current instanceof org.hibernate.exception.ConstraintViolationException h) {
                String name = h.getConstraintName();
                if (name != null && name.matches("[A-Za-z0-9_.-]{1,128}")) constraint = name;
            }
        }
        return "SQLState=" + state + " constraint=" + constraint;
    }


    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ApiResponse<Void>> handleApiException(
            ApiException ex
    ) {
        if (ex.status == HttpStatus.CONFLICT) {
            String ref = UUID.randomUUID().toString();
            // The original business reason is logged locally, not added to the API response.
            log.warn("[SOCIALHUB-409] ref={} origin={} reason={}", ref, origin(ex),
                    ex.getMessage() == null ? "unknown" : ex.getMessage().replaceAll("[\\r\\n]", " "));
        }
        return build(ex.status, ex.getMessage());
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ApiResponse<Void>> handleValidation(
            MethodArgumentNotValidException ex
    ) {
        String message = ex.getBindingResult()
                .getFieldErrors()
                .stream()
                .map(error -> ViApiMessages.validation(error.getField(), error.getCode(), error.getDefaultMessage()))
                .distinct()
                .collect(Collectors.joining("; "));

        if (message.isBlank()) {
            message = "Validation failed";
        }

        return build(HttpStatus.BAD_REQUEST, message);
    }

    @ExceptionHandler(ConstraintViolationException.class)
    public ResponseEntity<ApiResponse<Void>> handleConstraintViolation(
            ConstraintViolationException ex
    ) {
        return build(HttpStatus.BAD_REQUEST, "Invalid request parameters");
    }

    @ExceptionHandler({
            HttpMessageNotReadableException.class,
            MethodArgumentTypeMismatchException.class,
            MissingServletRequestParameterException.class
    })
    public ResponseEntity<ApiResponse<Void>> handleBadRequest(
            Exception ex
    ) {
        return build(HttpStatus.BAD_REQUEST, "Invalid request");
    }

    @ExceptionHandler(DataIntegrityViolationException.class)
    public ResponseEntity<ApiResponse<Void>> handleDataIntegrity(
            DataIntegrityViolationException ex
    ) {
        log.warn("[SOCIALHUB-409] ref={} origin={} type={} {}", UUID.randomUUID(),
                origin(ex), ex.getClass().getSimpleName(), sqlDetails(ex));
        return build(
                HttpStatus.CONFLICT,
                "Duplicate or referenced resource"
        );
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResponse<Void>> handleUnexpected(
            Exception ex
    ) {
        if (ex instanceof ResponseStatusException statusEx && statusEx.getStatusCode().value() == 409) {
            log.warn("[SOCIALHUB-409] ref={} origin={} reason={}", UUID.randomUUID(),
                    origin(ex), statusEx.getReason() == null ? "unknown" : statusEx.getReason().replaceAll("[\\r\\n]", " "));
        }
        return build(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "Internal server error"
        );
    }

    private ResponseEntity<ApiResponse<Void>> build(
            HttpStatus status,
            String message
    ) {
        return ResponseEntity
                .status(status)
                .body(ApiResponse.error(status.value(), message));
    }
}
