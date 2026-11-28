package com.coach.noam;

/**
 * noam turned away the relayed Bearer token (HTTP 401) — typically an access token that
 * expired while auth-client's cache still accepted it. Maps to HTTP 401 in
 * {@code ApiExceptionHandler}, so the browser refreshes the pair and retries once; it is a
 * {@link NoamUnavailableException} so the best-effort callers that swallow noam failures
 * per word keep doing so.
 */
public class NoamUnauthorizedException extends NoamUnavailableException {

    public NoamUnauthorizedException(String message) {
        super(message);
    }
}
