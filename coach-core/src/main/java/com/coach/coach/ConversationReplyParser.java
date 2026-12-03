package com.coach.coach;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

import com.coach.dto.CorrectionItem;

/**
 * Splits a 谈 tutor reply into the spoken text, the optional {@code ===CORRECCIONES===} block
 * and the trailing {@code ===TEMA===} line. Unlike {@link VerdictParser} the caller persists the
 * raw reply and derives these parts at read time. Tolerant, never throws: missing or malformed
 * blocks degrade to "no corrections" / "no topic", never to a broken reply.
 */
public final class ConversationReplyParser {

    static final String CORRECTIONS_MARKER = "===CORRECCIONES===";
    static final String TOPIC_MARKER = "===TEMA===";

    /**
     * Stands in for the spoken text when a reply is ONLY the blocks: returning empty content
     * would leave the client nothing to show or read aloud.
     */
    public static final String NO_SPOKEN_TEXT_PLACEHOLDER = "¿Seguimos?";

    private static final int TOPIC_MAX_WORDS = 2;
    private static final int TOPIC_MAX_CHARS = 30;
    private static final Set<String> DANGLING_WORDS = Set.of(
            "a", "al", "con", "de", "del", "en", "el", "la", "los", "las", "un", "una",
            "y", "e", "o", "u", "por", "para", "sin", "sobre", "entre");

    // The model's marker drifts ("=== Tema ===", "**===TEMA===**", glued to the spoken line):
    // every variant is rewritten to the canonical marker on a line of its own before splitting.
    private static final Pattern LOOSE_MARKER =
            Pattern.compile("(?iu)[*_]*\\s*={2,}\\s*(CORRECCIONES|TEMA)\\s*={2,}\\s*[*_]*");
    private static final Pattern MORE_NATURAL_LABEL = Pattern.compile("(?iu)^m[aá]s natural\\s*:\\s*");
    private static final Pattern ARROW = Pattern.compile("\\s*(?:→|->)\\s*");
    private static final Pattern EXPLANATION_SEPARATOR = Pattern.compile("(?:^|\\s+)[-–—]\\s+");
    private static final Pattern LIST_MARKER = Pattern.compile("^[-*•]\\s+");
    private static final Pattern TOPIC_PREFIX = Pattern.compile("(?iu)^tema\\s*:\\s*");
    private static final Pattern NON_WORD = Pattern.compile("[^\\p{L}\\p{N}\\s]+");
    private static final Pattern LEADING_NON_LETTER = Pattern.compile("^[^\\p{L}\\p{N}]+");

    public record ConversationReply(String spokenText, List<CorrectionItem> corrections, String topic) { }

    private ConversationReplyParser() { }

    public static ConversationReply parse(String answer) {
        if (answer == null) return new ConversationReply(NO_SPOKEN_TEXT_PLACEHOLDER, List.of(), null);
        var lines = normalizeMarkers(answer).split("\\R", -1);
        int correctionsIdx = indexOf(lines, CORRECTIONS_MARKER);
        int topicIdx = indexOf(lines, TOPIC_MARKER);
        if (correctionsIdx == -1 && topicIdx == -1)
            return new ConversationReply(spokenOrPlaceholder(answer), List.of(), null);

        int spokenEnd = correctionsIdx == -1 ? topicIdx
                : topicIdx == -1 ? correctionsIdx
                : Math.min(correctionsIdx, topicIdx);
        var spoken = String.join("\n", Arrays.copyOfRange(lines, 0, spokenEnd));
        int correctionsEnd = topicIdx > correctionsIdx ? topicIdx : lines.length;
        var corrections = correctionsIdx == -1
                ? List.<CorrectionItem>of()
                : corrections(Arrays.copyOfRange(lines, correctionsIdx + 1, correctionsEnd));
        var topic = topicIdx == -1 ? null : topic(Arrays.copyOfRange(lines, topicIdx + 1, lines.length));
        return new ConversationReply(spokenOrPlaceholder(spoken), corrections, topic);
    }

    private static String normalizeMarkers(String answer) {
        return LOOSE_MARKER.matcher(answer)
                .replaceAll(m -> "\n===" + m.group(1).toUpperCase(Locale.ROOT) + "===\n");
    }

    private static int indexOf(String[] lines, String marker) {
        for (int i = 0; i < lines.length; i++)
            if (lines[i].trim().equals(marker)) return i;
        return -1;
    }

    private static String spokenOrPlaceholder(String text) {
        var stripped = text.strip();
        return stripped.isEmpty() ? NO_SPOKEN_TEXT_PLACEHOLDER : stripped;
    }

    private static List<CorrectionItem> corrections(String[] lines) {
        var items = new ArrayList<CorrectionItem>();
        for (var raw : lines) {
            var line = LIST_MARKER.matcher(raw.trim()).replaceFirst("");
            var sides = ARROW.split(line, 2);
            if (sides.length < 2) continue;
            var original = sides[0].trim();
            var rest = EXPLANATION_SEPARATOR.split(sides[1], 2);
            var corrected = MORE_NATURAL_LABEL.matcher(rest[0].trim()).replaceFirst("");
            if (original.isEmpty() || corrected.isEmpty()) continue;
            var explanation = rest.length < 2 || rest[1].isBlank() ? null : rest[1].trim();
            items.add(new CorrectionItem(original, corrected, explanation));
        }
        return List.copyOf(items);
    }

    private static String topic(String[] lines) {
        for (var line : lines)
            if (!line.isBlank()) return cleanTopic(line);
        return null;
    }

    private static String cleanTopic(String line) {
        var text = LEADING_NON_LETTER.matcher(line.trim()).replaceFirst("");
        text = TOPIC_PREFIX.matcher(text).replaceFirst("");
        text = NON_WORD.matcher(text).replaceAll(" ").trim();
        if (text.isEmpty()) return null;
        var words = new ArrayList<>(Arrays.asList(text.split("\\s+")));
        while (words.size() > TOPIC_MAX_WORDS) words.remove(words.size() - 1);
        while (words.size() > 1 && String.join(" ", words).length() > TOPIC_MAX_CHARS)
            words.remove(words.size() - 1);
        // The cap can cut "Soledad en casa" to "Soledad en": a caption never ends on a connector.
        while (words.size() > 1 && DANGLING_WORDS.contains(words.get(words.size() - 1).toLowerCase(Locale.ROOT)))
            words.remove(words.size() - 1);
        var topic = String.join(" ", words);
        if (topic.length() > TOPIC_MAX_CHARS) topic = topic.substring(0, TOPIC_MAX_CHARS);
        return topic.substring(0, 1).toUpperCase(Locale.ROOT) + topic.substring(1);
    }
}
