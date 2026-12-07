package com.coach.language;

import java.util.Map;
import java.util.Set;

/**
 * The machine-read markers of one language's tutor replies, so the parsers stay language-neutral.
 * Changing a language's markers breaks parsing of that language's already-persisted 谈 history.
 *
 * @param verdict            line opening a 語 correction's verdict block, e.g. {@code ===EVALUACIÓN===}.
 * @param grades             verdict words (upper case) → noam grade ({@code GOOD}/{@code HARD}/{@code AGAIN}).
 * @param verdictPlaceholder stands in for the prose when a 語 reply is only the verdict block.
 * @param spokenPlaceholder  stands in for the spoken text when a 谈 reply is only its blocks.
 * @param corrections        line opening a 谈 reply's corrections block, e.g. {@code ===CORRECCIONES===}.
 * @param topic              line before a 谈 reply's topic line, e.g. {@code ===TEMA===}.
 * @param moreNatural        regex of the "more natural:" label stripped from a correction, without the colon.
 * @param danglingWords      lower-case connector words a capped 谈 topic must not end on.
 */
public record Markers(
        String verdict,
        Map<String, String> grades,
        String verdictPlaceholder,
        String spokenPlaceholder,
        String corrections,
        String topic,
        String moreNatural,
        Set<String> danglingWords
) {

    public Markers {
        grades = Map.copyOf(grades);
        danglingWords = Set.copyOf(danglingWords);
    }

    /** The bare word of a {@code ===WORD===} marker, e.g. {@code TEMA}. */
    static String word(String marker) {
        return marker.replace("=", "").trim();
    }

    /** The bare word of {@link #corrections()}, e.g. {@code CORRECCIONES}. */
    public String correctionsWord() {
        return word(corrections);
    }

    /** The bare word of {@link #topic()}, e.g. {@code TEMA}. */
    public String topicWord() {
        return word(topic);
    }
}
