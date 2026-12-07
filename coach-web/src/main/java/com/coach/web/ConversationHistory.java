package com.coach.web;

import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Function;

import com.coach.coach.CoachMeta;
import com.coach.coach.ConversationReplyParser;
import com.coach.coach.QuestionParser;
import com.coach.coach.SentenceParser;
import com.coach.dto.SentenceItem;
import com.coach.language.LanguageProfile;
import com.coach.model.CoachType;
import com.coach.store.ConversationFolder;
import com.coach.web.dto.MessageItem;
import com.coach.web.dto.Role;

/**
 * A stored conversation as the history endpoints return it: the persisted records, with
 * the read-time-derived {@code sentences} (a language's 語), {@code corrections} (its 谈) or
 * {@code question} (Claude Architect)
 * filled in on assistant turns. Shared by the own-chat and the admin routes.
 */
final class ConversationHistory {

    private ConversationHistory() { }

    /** The conversation's messages, or {@link ConversationNotFoundException} when the folder has none. */
    static List<MessageItem> load(ConversationFolder folder, String conversationId) {
        List<MessageItem> messages = folder.loadMessages(conversationId);
        if (messages.isEmpty())
            throw new ConversationNotFoundException("Conversation not found");
        var coachType = folder.coachMeta(conversationId)
                .map(CoachMeta::coachType)
                .orElse(CoachType.NONE);
        if (coachType == CoachType.CLAUDE_ARCHITECT)
            return enrichAssistant(messages, QuestionParser::parse, MessageItem::withQuestion);
        var language = LanguageProfile.forType(coachType);
        if (language.isEmpty()) return messages;
        var profile = language.get();
        if (coachType == profile.coachType())
            return enrichAssistant(messages, ConversationHistory::parseSentences, MessageItem::withSentences);
        return enrichAssistant(messages, text -> ConversationReplyParser.parse(text, profile.markers()),
                (m, reply) -> m.withCorrections(reply.spokenText(), reply.corrections()));
    }

    /** User replies in a stored conversation, the synthetic opening instruction excluded. */
    static long userReplies(ConversationFolder folder, String conversationId) {
        var userTurns = folder.loadMessages(conversationId).stream()
                .filter(m -> m.role() == Role.USER)
                .count();
        return Math.max(0, userTurns - 1);
    }

    static List<SentenceItem> parseSentences(String text) {
        var parsed = SentenceParser.parse(text);
        return parsed.isEmpty() ? null : parsed;
    }

    private static <T> List<MessageItem> enrichAssistant(
            List<MessageItem> messages,
            Function<String, T> parse,
            BiFunction<MessageItem, T, MessageItem> enrich) {
        return messages.stream().map(m -> {
            if (m.role() != Role.ASSISTANT) return m;
            T v = parse.apply(m.content());
            return v == null ? m : enrich.apply(m, v);
        }).toList();
    }
}
