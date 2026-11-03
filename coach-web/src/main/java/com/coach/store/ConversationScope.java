package com.coach.store;

import java.util.UUID;

/**
 * Whose conversations a request reads and writes, decided by folder: {@link Legacy} is the
 * {@code <conversations-dir>/} root every anonymous request uses (today's files), and
 * {@link User} is {@code <conversations-dir>/users/<uuid>/}, owned by an auth user id.
 * Ids are only ever {@link UUID}s, so a scope can never resolve outside its folder.
 */
public sealed interface ConversationScope {

    ConversationScope LEGACY = new Legacy();

    /** Stable string form, e.g. for keying in-memory state per scope. */
    String key();

    record Legacy() implements ConversationScope {
        @Override
        public String key() {
            return "legacy";
        }
    }

    record User(UUID id) implements ConversationScope {
        @Override
        public String key() {
            return "user:" + id;
        }
    }
}
