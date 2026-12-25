package com.payflow.common;

import jakarta.validation.ConstraintViolationException;
import org.springframework.dao.DataAccessException;
import org.springframework.http.*;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.RestClientException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

/** RFC 9457 responses without SQL statements, credentials, or user payloads. */
@RestControllerAdvice
public class ApiErrors {
    @ExceptionHandler(ApiException.class)
    ResponseEntity<ProblemDetail> domain(ApiException ex) { return problem(ex.status(), ex.getMessage()); }

    @ExceptionHandler({MethodArgumentNotValidException.class, ConstraintViolationException.class,
        HttpMessageNotReadableException.class, MethodArgumentTypeMismatchException.class})
    ResponseEntity<ProblemDetail> validation(Exception ex) {
        return problem(HttpStatus.BAD_REQUEST, "Invalid request data");
    }

    @ExceptionHandler({DataAccessException.class, RestClientException.class})
    ResponseEntity<ProblemDetail> infrastructure(Exception ex) {
        LoggerFactory.getLogger(ApiErrors.class).error("Infrastructure operation failed: {}", ex.getClass().getSimpleName());
        return problem(HttpStatus.SERVICE_UNAVAILABLE, "Service temporarily unavailable; retry with the same idempotency key");
    }

    private ResponseEntity<ProblemDetail> problem(HttpStatus status, String detail) {
        var body = ProblemDetail.forStatusAndDetail(status, detail);
        body.setProperty("correlationId", MDC.get("correlationId"));
        return ResponseEntity.status(status).body(body);
    }
}
