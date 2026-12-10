package com.coach.language;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import com.coach.coach.CoachMeta;
import com.coach.coach.InvalidRequestException;
import com.coach.coach.Text;
import com.coach.coach.TranscriptMessage;
import com.coach.dto.TopicSection;
import com.coach.word.WordPair;

import static java.lang.String.format;

/**
 * A language coach (語 sentences, 字 words, 文 documents, 谈 conversation). The shared behaviour
 * is all default methods driven by {@link #profile()}; an implementation overrides one only where
 * its language really behaves differently.
 */
public interface LanguageCoach {

    /**
     * User replies (opening instruction excluded) after which a 谈 chat's topic is captured
     * into its {@link CoachMeta#topic()}, once, never overwritten.
     */
    int CONVERSATION_TOPIC_AFTER_ROUNDS = 3;

    /** This language's data: codes, labels, prompts and markers. */
    LanguageProfile profile();

    /**
     * The meta for a new 語 chat. A blank/null {@code topic} is a topic-less chat (字 word
     * seeding) and skips validation; any other topic must be one of {@link #topics(Path)}.
     */
    default CoachMeta start(String topic, Path coachesDir) {
        var type = profile().coachType();
        if (topic == null || topic.isBlank()) return new CoachMeta(type, null, null);
        if (topics(coachesDir).stream().noneMatch(s -> s.topics().contains(topic)))
            throw new InvalidRequestException("Unknown " + profile().topicsDir() + " topic: " + topic);
        return new CoachMeta(type, null, topic);
    }

    /** The meta for a new 谈 chat: no file, no topic until it is captured. */
    default CoachMeta startConversation() {
        return new CoachMeta(profile().conversationType(), null, null);
    }

    /**
     * Topics as ordered level sections, one per {@code <prefix><level>.txt} under the topics dir
     * (e.g. {@code temas-b1.txt} → level {@code B1}), sorted by filename so levels ascend. Each
     * file's lines are trimmed and blanks skipped, in file order; empty files are dropped. No
     * section at all is an error.
     */
    default List<TopicSection> topics(Path coachesDir) {
        var dir = coachesDir.resolve(profile().topicsDir());
        var prefix = Pattern.quote(profile().topicFilePrefix());
        var fileName = Pattern.compile("(?i)" + prefix + ".+\\.txt");
        try (Stream<Path> files = Files.list(dir)) {
            var sections = files
                    .filter(Files::isRegularFile)
                    .filter(p -> fileName.matcher(p.getFileName().toString()).matches())
                    .sorted()
                    .map(p -> new TopicSection(levelOf(p, prefix), topicLines(p)))
                    .filter(s -> s.topics().isEmpty() == false)
                    .toList();
            if (sections.isEmpty())
                throw new IllegalStateException("No " + profile().topicsDir() + " topics found: " + dir);
            return sections;
        } catch (IOException e) {
            throw new IllegalStateException("No " + profile().topicsDir() + " topics found: " + dir, e);
        }
    }

    /** The opening 語 turn: typed {@code words}, or (null words) words from an attachment. */
    default String openingPrompt(String topic, String words) {
        var prompts = profile().prompts();
        if (words == null) return format(prompts.openingWithAttachment(), topic);
        var topicClause = topic == null ? "" : " «" + topic + "»";
        return format(prompts.openingWithWords(), topicClause, words);
    }

    /**
     * The system prompt of every turn: 語 persona (+ topic, + verdict instruction) or the 谈 persona
     * (+ the forgiving clause when {@code forgiving}; ignored by 語).
     */
    default String systemPrompt(CoachMeta meta, boolean verdicts, boolean forgiving) {
        var prompts = profile().prompts();
        if (meta.coachType() == profile().conversationType())
            return forgiving
                    ? prompts.conversationPersona() + "\n\n" + prompts.conversationForgiving()
                    : prompts.conversationPersona();
        var base = meta.topic() == null
                ? prompts.persona()
                : prompts.persona() + "\n\n" + format(prompts.topicClause(), meta.topic());
        return verdicts ? base + "\n\n" + prompts.verdictInstruction() : base;
    }

    /**
     * Renders stored messages as {@code <student>: …} / {@code <tutor>: …} lines (raw assistant
     * content, blocks included), skipping the synthetic opening instruction.
     */
    default String conversationTranscript(List<TranscriptMessage> messages) {
        var prompts = profile().prompts();
        return messages.stream()
                .filter(m -> m.content().equals(prompts.conversationOpening()) == false)
                .map(m -> (m.role().equals("assistant") ? prompts.tutorLabel() : prompts.studentLabel())
                        + ": " + m.content())
                .collect(Collectors.joining("\n"));
    }

    /** Whether a 字 {@code answer} is right for {@code pair}: case/accent-insensitive, any variant counts. */
    default boolean matches(String answer, WordPair pair) {
        if (answer == null || answer.isBlank()) return false;
        var key = Text.normalizeKey(answer);
        return Stream.concat(Stream.of(pair.target()), pair.variants().stream())
                .anyMatch(v -> key.equals(Text.normalizeKey(v)));
    }

    private static String levelOf(Path path, String quotedPrefix) {
        return path.getFileName().toString()
                .replaceFirst("(?i)^" + quotedPrefix, "")
                .replaceFirst("(?i)\\.txt$", "")
                .toUpperCase(Locale.ROOT);
    }

    private static List<String> topicLines(Path path) {
        try {
            return Files.readAllLines(path).stream()
                    .map(String::trim)
                    .filter(s -> s.isEmpty() == false)
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
