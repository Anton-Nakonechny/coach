package com.coach.coach;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import com.coach.dto.CorrectionItem;
import com.coach.language.Markers;

/**
 * Splits a 谈 tutor reply into the spoken text, the optional corrections block and the trailing
 * topic line, whose markers ({@code ===CORRECCIONES===} / {@code ===TEMA===} for Spanish) come from
 * the language's {@link Markers}. Unlike {@link VerdictParser} the caller persists the raw reply and
 * derives these parts at read time. Tolerant, never throws: missing or malformed blocks degrade to
 * "no corrections" / "no topic", never to a broken reply.
 */
public final class ConversationReplyParser {

    private static final int TOPIC_MAX_WORDS = 2;
    private static final int TOPIC_MAX_CHARS = 30;

    static final Pattern ARROW = Pattern.compile("\\s*(?:→|->)\\s*");
    static final Pattern EXPLANATION_SEPARATOR = Pattern.compile("(?:^|\\s+)[-–—]\\s+");
    static final Pattern LIST_MARKER = Pattern.compile("^[-*•]\\s+");
    private static final Pattern NON_WORD = Pattern.compile("[^\\p{L}\\p{N}\\s]+");
    private static final Pattern LEADING_NON_LETTER = Pattern.compile("^[^\\p{L}\\p{N}]+");

    public record ConversationReply(String spokenText, List<CorrectionItem> corrections, String topic) { }

    private ConversationReplyParser() { }

    public static ConversationReply parse(String answer, Markers markers) {
        var placeholder = markers.spokenPlaceholder();
        if (answer == null) return new ConversationReply(placeholder, List.of(), null);
        var lines = normalizeMarkers(answer, markers).split("\\R", -1);
        int correctionsIdx = indexOf(lines, markers.corrections());
        int topicIdx = indexOf(lines, markers.topic());
        if (correctionsIdx == -1 && topicIdx == -1)
            return new ConversationReply(spokenOr(answer, placeholder), List.of(), null);

        int spokenEnd = correctionsIdx == -1 ? topicIdx
                : topicIdx == -1 ? correctionsIdx
                : Math.min(correctionsIdx, topicIdx);
        var spoken = String.join("\n", Arrays.copyOfRange(lines, 0, spokenEnd));
        int correctionsEnd = topicIdx > correctionsIdx ? topicIdx : lines.length;
        var corrections = correctionsIdx == -1
                ? List.<CorrectionItem>of()
                : corrections(Arrays.copyOfRange(lines, correctionsIdx + 1, correctionsEnd), markers);
        var topic = topicIdx == -1 ? null : topic(Arrays.copyOfRange(lines, topicIdx + 1, lines.length), markers);
        return new ConversationReply(spokenOr(spoken, placeholder), corrections, topic);
    }

    /** The "more natural:" label of {@code markers}, matched case-insensitively at a correction's start. */
    static Pattern moreNaturalLabel(Markers markers) {
        return Pattern.compile("(?iu)^" + markers.moreNatural() + "\\s*:\\s*");
    }

    // The model's marker drifts ("=== Tema ===", "**===TEMA===**", glued to the spoken line):
    // every variant is rewritten to the canonical marker on a line of its own before splitting.
    private static String normalizeMarkers(String answer, Markers markers) {
        var words = Pattern.quote(markers.correctionsWord()) + "|" + Pattern.quote(markers.topicWord());
        var loose = Pattern.compile("(?iu)[*_]*\\s*={2,}\\s*(" + words + ")\\s*={2,}\\s*[*_]*");
        return loose.matcher(answer)
                .replaceAll(m -> "\n===" + m.group(1).toUpperCase(Locale.ROOT) + "===\n");
    }

    private static int indexOf(String[] lines, String marker) {
        for (int i = 0; i < lines.length; i++)
            if (lines[i].trim().equals(marker)) return i;
        return -1;
    }

    private static String spokenOr(String text, String placeholder) {
        var stripped = text.strip();
        return stripped.isEmpty() ? placeholder : stripped;
    }

    private static List<CorrectionItem> corrections(String[] lines, Markers markers) {
        var moreNatural = moreNaturalLabel(markers);
        var items = new ArrayList<CorrectionItem>();
        for (var raw : lines) {
            var line = LIST_MARKER.matcher(raw.trim()).replaceFirst("");
            var sides = ARROW.split(line, 2);
            if (sides.length < 2) continue;
            var original = sides[0].trim();
            var rest = EXPLANATION_SEPARATOR.split(sides[1], 2);
            var corrected = moreNatural.matcher(rest[0].trim()).replaceFirst("");
            if (original.isEmpty() || corrected.isEmpty()) continue;
            var explanation = rest.length < 2 || rest[1].isBlank() ? null : rest[1].trim();
            items.add(new CorrectionItem(original, corrected, explanation));
        }
        return List.copyOf(items);
    }

    private static String topic(String[] lines, Markers markers) {
        for (var line : lines)
            if (line.isBlank() == false) return cleanTopic(line, markers);
        return null;
    }

    private static String cleanTopic(String line, Markers markers) {
        var topicPrefix = Pattern.compile("(?iu)^" + Pattern.quote(markers.topicWord()) + "\\s*:\\s*");
        var text = LEADING_NON_LETTER.matcher(line.trim()).replaceFirst("");
        text = topicPrefix.matcher(text).replaceFirst("");
        text = NON_WORD.matcher(text).replaceAll(" ").trim();
        if (text.isEmpty()) return null;
        var words = new ArrayList<>(Arrays.asList(text.split("\\s+")));
        while (words.size() > TOPIC_MAX_WORDS) words.remove(words.size() - 1);
        while (words.size() > 1 && String.join(" ", words).length() > TOPIC_MAX_CHARS)
            words.remove(words.size() - 1);
        // The cap can cut "Soledad en casa" to "Soledad en": a caption never ends on a connector.
        while (words.size() > 1 && markers.danglingWords().contains(words.get(words.size() - 1).toLowerCase(Locale.ROOT)))
            words.remove(words.size() - 1);
        var topic = String.join(" ", words);
        if (topic.length() > TOPIC_MAX_CHARS) topic = topic.substring(0, TOPIC_MAX_CHARS);
        return topic.substring(0, 1).toUpperCase(Locale.ROOT) + topic.substring(1);
    }
}
