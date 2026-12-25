package com.payflow.common;

import org.springframework.http.HttpStatus;

/** A safe, client-visible domain failure without infrastructure details. */
public class ApiException extends RuntimeException {
    private final HttpStatus status;

    public ApiException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public HttpStatus status() { return status; }
}
