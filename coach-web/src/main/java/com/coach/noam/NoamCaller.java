package com.coach.noam;

/**
 * Who a noam call acts for. {@link Token} relays a signed-in user's auth-service access token
 * to noam's token-scoped {@code /me/*} routes; {@link Legacy} is the anonymous caller, which
 * falls back to the deprecated {@code /users/{id}} routes with the configured yml ids.
 */
public sealed interface NoamCaller {

    record Token(String accessToken) implements NoamCaller { }

    record Legacy() implements NoamCaller { }
}
