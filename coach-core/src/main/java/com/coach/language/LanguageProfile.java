package com.coach.language;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import com.coach.model.CoachType;

/**
 * Everything that makes one language coach different from another, as plain data: ids and
 * language codes, labels, the topic files, every prompt and the reply {@link Markers}.
 * Static constants rather than Spring beans on purpose, so {@code CoachMeta.preview()} and the
 * parsers can reach them without a bean; behaviour lives in {@link LanguageCoach}.
 *
 * @param key               URL key, e.g. {@code spanish} ({@code /api/spanish/words}).
 * @param coachType         the 語 coach type (also 字 and 文 seeding).
 * @param conversationType  the 谈 coach type.
 * @param studyLang         noam code of the language studied, e.g. {@code es}.
 * @param refLang           noam code of the student's reference language, e.g. {@code en}.
 * @param region            noam region of new lexemes, or null.
 * @param flag              sidebar flag, e.g. 🇪🇸.
 * @param label             sidebar label, e.g. {@code Español}.
 * @param vocabularyLabel   sidebar suffix of a topic-less 語 chat.
 * @param conversationLabel sidebar caption of a 谈 chat before its topic is captured.
 * @param topicsDir         folder under the coaches dir holding the topic files.
 * @param topicFilePrefix   topic file name prefix, e.g. {@code temas-} for {@code temas-b1.txt}.
 * @param prompts           every prompt text of this language.
 * @param markers           the markers its tutor replies carry.
 */
public record LanguageProfile(
        String key,
        CoachType coachType,
        CoachType conversationType,
        String studyLang,
        String refLang,
        String region,
        String flag,
        String label,
        String vocabularyLabel,
        String conversationLabel,
        String topicsDir,
        String topicFilePrefix,
        Prompts prompts,
        Markers markers
) {

    /**
     * Prompt texts of one language.
     *
     * @param persona               語 tutor persona.
     * @param topicClause           appended to the persona when a topic is set; {@code %s} = topic.
     * @param verdictInstruction    appended when verdicts are reported to noam.
     * @param openingWithWords      opening turn with typed words; {@code %s} = topic clause, words.
     * @param openingWithAttachment opening turn with words in an attachment; {@code %s} = topic.
     * @param wordTranslate         system prompt of the 字 translate step.
     * @param conversationPersona   谈 tutor persona.
     * @param conversationForgiving appended to the 谈 persona in 😌 forgiving mode.
     * @param conversationOpening   synthetic first user turn of a 谈 chat.
     * @param conversationSummary   system prompt of the 谈 summary call.
     * @param conversationSummaryForgiving appended to the summary prompt in 😌 forgiving mode.
     * @param studentLabel          transcript label of the student's turns, e.g. {@code Estudiante}.
     * @param tutorLabel            transcript label of the tutor's turns.
     */
    public record Prompts(
            String persona,
            String topicClause,
            String verdictInstruction,
            String openingWithWords,
            String openingWithAttachment,
            String wordTranslate,
            String conversationPersona,
            String conversationForgiving,
            String conversationOpening,
            String conversationSummary,
            String conversationSummaryForgiving,
            String studentLabel,
            String tutorLabel
    ) { }

    public static final LanguageProfile SPANISH = new LanguageProfile(
            "spanish",
            CoachType.SPANISH,
            CoachType.SPANISH_CONVERSATION,
            "es",
            "en",
            "ES-Spain",
            "🇪🇸",
            "Español",
            "Vocabulario",
            "Conversación",
            "Spanish",
            "temas-",
            new Prompts(
                    SpanishPrompts.PERSONA,
                    "Tema de práctica: %s",
                    SpanishPrompts.VERDICT_INSTRUCTION,
                    SpanishPrompts.OPENING_WITH_WORDS,
                    SpanishPrompts.OPENING_WITH_ATTACHMENT,
                    SpanishPrompts.WORD_TRANSLATE,
                    SpanishPrompts.CONVERSATION_PERSONA,
                    SpanishPrompts.CONVERSATION_FORGIVING,
                    "Empieza la conversación.",
                    SpanishPrompts.CONVERSATION_SUMMARY,
                    SpanishPrompts.CONVERSATION_SUMMARY_FORGIVING,
                    "Estudiante",
                    "Tutor"),
            new Markers(
                    "===EVALUACIÓN===",
                    Map.of("CORRECTO", "GOOD", "PARCIAL", "HARD", "INCORRECTO", "AGAIN"),
                    "Revisión completada.",
                    "¿Seguimos?",
                    "===CORRECCIONES===",
                    "===TEMA===",
                    "m[aá]s natural",
                    Set.of("a", "al", "con", "de", "del", "en", "el", "la", "los", "las", "un", "una",
                            "y", "e", "o", "u", "por", "para", "sin", "sobre", "entre")));

    public static final LanguageProfile ENGLISH = new LanguageProfile(
            "english",
            CoachType.ENGLISH,
            CoachType.ENGLISH_CONVERSATION,
            "en",
            "uk",
            null,
            "🇬🇧",
            "English",
            "Vocabulary",
            "Conversation",
            "English",
            "topics-",
            new Prompts(
                    EnglishPrompts.PERSONA,
                    "Practice topic: %s",
                    EnglishPrompts.VERDICT_INSTRUCTION,
                    EnglishPrompts.OPENING_WITH_WORDS,
                    EnglishPrompts.OPENING_WITH_ATTACHMENT,
                    EnglishPrompts.WORD_TRANSLATE,
                    EnglishPrompts.CONVERSATION_PERSONA,
                    EnglishPrompts.CONVERSATION_FORGIVING,
                    "Start the conversation.",
                    EnglishPrompts.CONVERSATION_SUMMARY,
                    EnglishPrompts.CONVERSATION_SUMMARY_FORGIVING,
                    "Student",
                    "Tutor"),
            new Markers(
                    "===VERDICT===",
                    Map.of("CORRECT", "GOOD", "PARTIAL", "HARD", "INCORRECT", "AGAIN"),
                    "Review complete.",
                    "Shall we go on?",
                    "===CORRECTIONS===",
                    "===TOPIC===",
                    "more natural",
                    Set.of("a", "an", "the", "and", "or", "but", "of", "to", "in", "on", "at", "for",
                            "with", "by", "from", "about", "as", "into")));

    /** Every language profile, in sidebar order. */
    public static final List<LanguageProfile> ALL = List.of(SPANISH, ENGLISH);

    /** The profile owning {@code type}, as its 語 or its 谈 coach type. */
    public static Optional<LanguageProfile> forType(CoachType type) {
        return ALL.stream().filter(p -> p.owns(type)).findFirst();
    }

    /** Whether {@code type} is this language's 語 or 谈 coach type. */
    public boolean owns(CoachType type) {
        return type == coachType || type == conversationType;
    }
}
