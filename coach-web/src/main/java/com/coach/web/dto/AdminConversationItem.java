package com.coach.web.dto;

import java.time.Instant;
import java.util.UUID;

/**
 * A conversation in the cross-user admin listing: {@link ConversationItem}'s fields plus
 * its owner ({@code ownerId}/{@code ownerEmail} both null for a legacy, unowned chat) and
 * the file's last-modified time, which orders the merged list newest-first.
 */
public record AdminConversationItem(
        UUID ownerId,
        String ownerEmail,
        String conversationId,
        String preview,
        String coachType,
        boolean summarized,
        Instant updatedAt
) { }
