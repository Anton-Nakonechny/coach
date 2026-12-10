package com.coach.language;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.coach.coach.CoachMeta;
import com.coach.coach.InvalidRequestException;
import com.coach.coach.TranscriptMessage;
import com.coach.dto.TopicSection;
import com.coach.model.CoachType;
import com.coach.word.WordPair;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EnglishCoachTest {

    private final EnglishCoach coach = new EnglishCoach();

    @Test
    void profile_isEnglish() {
        assertThat(coach.profile()).isEqualTo(LanguageProfile.ENGLISH);
    }

    @Test
    void matches_variantSpelling_true() {
        var pair = new WordPair("колір", "colour", List.of("color"), null);

        assertThat(coach.matches("color", pair)).isTrue();
        assertThat(coach.matches("Colour", pair)).isTrue();
        assertThat(coach.matches("collar", pair)).isFalse();
    }

    @Test
    void conversationTranscript_studentAndTutorLabels_openingSkipped() {
        var messages = List.of(
                new TranscriptMessage("user", "Start the conversation."),
                new TranscriptMessage("assistant", "Hi! How was your day?"),
                new TranscriptMessage("user", "I have been to the office yesterday"));

        assertThat(coach.conversationTranscript(messages)).isEqualTo(
                "Tutor: Hi! How was your day?\nStudent: I have been to the office yesterday");
    }

    @Test
    void systemPrompt_topicAndVerdicts_personaPracticeTopicThenVerdictInstruction() {
        var prompts = LanguageProfile.ENGLISH.prompts();

        var system = coach.systemPrompt(new CoachMeta(CoachType.ENGLISH, null, "Present perfect"), true, false);

        assertThat(system).isEqualTo(prompts.persona() + "\n\nPractice topic: Present perfect\n\n"
                + prompts.verdictInstruction());
    }

    @Test
    void systemPrompt_conversation_conversationPersonaOnly() {
        var system = coach.systemPrompt(new CoachMeta(CoachType.ENGLISH_CONVERSATION, null, null), true, false);

        assertThat(system).isEqualTo(LanguageProfile.ENGLISH.prompts().conversationPersona());
    }

    @Test
    void systemPrompt_conversationForgivingTrue_appendsForgivingClause() {
        var prompts = LanguageProfile.ENGLISH.prompts();

        var system = coach.systemPrompt(new CoachMeta(CoachType.ENGLISH_CONVERSATION, null, null), false, true);

        assertThat(system).isEqualTo(prompts.conversationPersona() + "\n\n" + prompts.conversationForgiving());
    }

    @Test
    void systemPrompt_conversationForgivingFalse_equalsPersonaExactly() {
        var system = coach.systemPrompt(new CoachMeta(CoachType.ENGLISH_CONVERSATION, null, null), false, false);

        assertThat(system).isEqualTo(LanguageProfile.ENGLISH.prompts().conversationPersona());
    }

    @Test
    void systemPrompt_languageChatForgivingTrue_ignoresForgiving() {
        var system = coach.systemPrompt(new CoachMeta(CoachType.ENGLISH, null, null), false, true);

        assertThat(system).isEqualTo(LanguageProfile.ENGLISH.prompts().persona());
    }

    @Test
    void openingPrompt_withWords_asksForUkrainianSentencesWithEnglishHints() {
        var opening = coach.openingPrompt("Present perfect", "colour, borrow");

        assertThat(opening).contains("«Present perfect»", "colour, borrow", "Ukrainian");
    }

    @Test
    void topics_readsTopicsFilesByLevel(@TempDir Path coachesDir) throws IOException {
        var dir = Files.createDirectories(coachesDir.resolve("English"));
        Files.writeString(dir.resolve("topics-b1.txt"), "Present perfect\n\nUsed to");
        Files.writeString(dir.resolve("topics-b2.txt"), "Mixed conditionals");
        Files.writeString(dir.resolve("temas-b1.txt"), "Ser y estar");

        assertThat(coach.topics(coachesDir)).containsExactly(
                new TopicSection("B1", List.of("Present perfect", "Used to")),
                new TopicSection("B2", List.of("Mixed conditionals")));
    }

    @Test
    void start_unknownTopic_throws(@TempDir Path coachesDir) throws IOException {
        var dir = Files.createDirectories(coachesDir.resolve("English"));
        Files.writeString(dir.resolve("topics-b1.txt"), "Present perfect");

        assertThatThrownBy(() -> coach.start("Ser y estar", coachesDir))
                .isInstanceOf(InvalidRequestException.class);
    }
}
