package com.coach.web.dto;

import java.time.Instant;
import java.util.UUID;

/** A signed-in user known from {@code users/<uuid>/user.json}, for the admin owner filter. */
public record AdminUserItem(
        UUID userId,
        String email,
        Instant lastSeenAt,
        int conversationCount
) { }
