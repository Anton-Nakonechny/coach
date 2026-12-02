package com.coach.web;

import org.springframework.http.HttpStatus;

/** Refused access to {@code /api/admin/**}: 401 without a sign-in, 403 for a non-admin. */
public class AdminAccessDeniedException extends RuntimeException {

    private final HttpStatus status;

    public AdminAccessDeniedException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public HttpStatus status() {
        return status;
    }
}
