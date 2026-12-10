package com.coach.language;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.coach.coach.CoachMeta;
import com.coach.coach.TranscriptMessage;
import com.coach.model.CoachType;
import com.coach.word.WordPair;

import static org.assertj.core.api.Assertions.assertThat;

class SpanishCoachTest {

    private final SpanishCoach coach = new SpanishCoach();

    @Test
    void conversationTranscript_openingSkippedRolesLabeledBlocksKept() {
        var reply = "¿Qué hiciste?\n===CORRECCIONES===\nyo he ido → fui\n===TEMA===\nViaje";
        var messages = List.of(
                new TranscriptMessage("user", LanguageProfile.SPANISH.prompts().conversationOpening()),
                new TranscriptMessage("assistant", "Hola, ¿qué tal?"),
                new TranscriptMessage("user", "Ayer yo he ido a Madrid"),
                new TranscriptMessage("assistant", reply));

        var transcript = coach.conversationTranscript(messages);

        assertThat(transcript).isEqualTo("Tutor: Hola, ¿qué tal?\n"
                + "Estudiante: Ayer yo he ido a Madrid\n"
                + "Tutor: " + reply);
    }

    @Test
    void conversationTranscript_noMessages_empty() {
        assertThat(coach.conversationTranscript(List.of())).isEmpty();
    }

    @Test
    void summarySystem_mentionsFormatAndFallback() {
        assertThat(LanguageProfile.SPANISH.prompts().conversationSummary())
                .contains("===CORRECCIONES===", "→", "—");
    }

    @Test
    void conversationOpening_isUnchanged() {
        assertThat(LanguageProfile.SPANISH.prompts().conversationOpening()).isEqualTo("Empieza la conversación.");
    }

    @Test
    void systemPrompt_topicAndVerdicts_personaTopicClauseThenVerdictInstruction() {
        var prompts = LanguageProfile.SPANISH.prompts();

        var system = coach.systemPrompt(new CoachMeta(CoachType.SPANISH, null, "Ser y estar"), true, false);

        assertThat(system).isEqualTo(prompts.persona() + "\n\nTema de práctica: Ser y estar\n\n"
                + prompts.verdictInstruction());
    }

    @Test
    void systemPrompt_conversation_conversationPersonaOnly() {
        var system = coach.systemPrompt(coach.startConversation(), true, false);

        assertThat(system).isEqualTo(LanguageProfile.SPANISH.prompts().conversationPersona());
    }

    @Test
    void systemPrompt_conversationForgivingTrue_appendsForgivingClause() {
        var prompts = LanguageProfile.SPANISH.prompts();

        var system = coach.systemPrompt(coach.startConversation(), false, true);

        assertThat(system).isEqualTo(prompts.conversationPersona() + "\n\n" + prompts.conversationForgiving());
    }

    @Test
    void systemPrompt_conversationForgivingFalse_equalsPersonaExactly() {
        var system = coach.systemPrompt(coach.startConversation(), false, false);

        assertThat(system).isEqualTo(LanguageProfile.SPANISH.prompts().conversationPersona());
    }

    @Test
    void systemPrompt_languageChatForgivingTrue_ignoresForgiving() {
        var system = coach.systemPrompt(new CoachMeta(CoachType.SPANISH, null, null), false, true);

        assertThat(system).isEqualTo(LanguageProfile.SPANISH.prompts().persona());
    }

    @Test
    void openingPrompt_topicAndWords_quotesTopic() {
        assertThat(coach.openingPrompt("Ser y estar", "caber"))
                .startsWith("Quiero practicar «Ser y estar» usando las siguientes palabras:\ncaber\n");
    }

    @Test
    void matches_accentAndCaseInsensitive_true() {
        assertThat(coach.matches(" CRANEO ", new WordPair("skull", "cráneo", List.of(), null))).isTrue();
    }

    @Test
    void matches_variant_true() {
        assertThat(coach.matches("colour", new WordPair("колір", "color", List.of("colour"), null))).isTrue();
    }

    @Test
    void matches_blankOrWrong_false() {
        var pair = new WordPair("skull", "cráneo", List.of(), null);

        assertThat(coach.matches("  ", pair)).isFalse();
        assertThat(coach.matches("pala", pair)).isFalse();
    }
}
