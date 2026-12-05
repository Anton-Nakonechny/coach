package com.coach.coach;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.regex.Pattern;

import com.coach.dto.SummaryItem;
import com.coach.language.Markers;

/**
 * Parses the summary LLM output of a 谈 chat: one line per item, either a correction
 * ({@code original → corregido}) or an expression ({@code expresión — significado}). The
 * language's {@link Markers} supply the "more natural:" label stripped from a correction. Tolerant,
 * never throws: unparseable lines are skipped.
 */
public final class ConversationSummaryParser {

    private static final Pattern NUMBER_MARKER = Pattern.compile("^\\d+[.)]\\s+");

    private ConversationSummaryParser() { }

    public static List<SummaryItem> parse(String answer, Markers markers) {
        var moreNatural = ConversationReplyParser.moreNaturalLabel(markers);
        if (answer == null) return List.of();
        var items = new ArrayList<SummaryItem>();
        var seen = new HashSet<String>();
        for (var raw : answer.split("\\R")) {
            var item = item(stripMarkers(raw.trim()), moreNatural);
            if (item == null) continue;
            if (seen.add(Text.normalizeKey(item.phrase()))) items.add(item);
        }
        return List.copyOf(items);
    }

    private static String stripMarkers(String line) {
        var text = line;
        var previous = "";
        while (previous.equals(text) == false) {
            previous = text;
            text = ConversationReplyParser.LIST_MARKER.matcher(text).replaceFirst("");
            text = NUMBER_MARKER.matcher(text).replaceFirst("");
        }
        return text;
    }

    private static SummaryItem item(String line, Pattern moreNatural) {
        var arrow = ConversationReplyParser.ARROW.split(line, 2);
        if (arrow.length == 2) return correction(arrow[0].trim(), arrow[1], moreNatural);
        var sides = ConversationReplyParser.EXPLANATION_SEPARATOR.split(line, 2);
        if (sides.length < 2) return null;
        var phrase = sides[0].trim();
        var note = sides[1].trim();
        if (phrase.isEmpty() || note.isEmpty()) return null;
        return new SummaryItem(null, phrase, note);
    }

    private static SummaryItem correction(String original, String right, Pattern moreNatural) {
        var rest = ConversationReplyParser.EXPLANATION_SEPARATOR.split(right, 2);
        var corrected = moreNatural.matcher(rest[0].trim()).replaceFirst("");
        if (original.isEmpty() || corrected.isEmpty()) return null;
        return new SummaryItem(original, corrected, null);
    }
}
