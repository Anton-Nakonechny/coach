package com.coach.web;

/** Raised when a signed-in caller starts a language chat whose noam study profile noam confirms is absent → 403. */
public class NoProfileException extends RuntimeException {
    public NoProfileException(String message) {
        super(message);
    }
}
