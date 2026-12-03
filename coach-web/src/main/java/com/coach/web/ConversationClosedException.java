package com.coach.web;

/** Raised when a turn is sent to a summarized (closed) conversation → 409. */
public class ConversationClosedException extends RuntimeException {
    public ConversationClosedException(String message) {
        super(message);
    }
}
