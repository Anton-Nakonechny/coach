package com.coach.coach;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.coach.config.AppConfig;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CoachServiceTranscriptTest {

    private CoachService service() {
        var config = mock(AppConfig.class);
        when(config.coachesDir()).thenReturn("coaches");
        return new CoachService(config, null);
    }

    @Test
    void conversationTranscript_openingSkippedRolesLabeledBlocksKept() {
        var reply = "¿Qué hiciste?\n===CORRECCIONES===\nyo he ido → fui\n===TEMA===\nViaje";
        var messages = List.of(
                new TranscriptMessage("user", CoachService.SPANISH_CONVERSATION_OPENING_INSTRUCTION),
                new TranscriptMessage("assistant", "Hola, ¿qué tal?"),
                new TranscriptMessage("user", "Ayer yo he ido a Madrid"),
                new TranscriptMessage("assistant", reply));

        var transcript = service().conversationTranscript(messages);

        assertThat(transcript).isEqualTo("Tutor: Hola, ¿qué tal?\n"
                + "Estudiante: Ayer yo he ido a Madrid\n"
                + "Tutor: " + reply);
    }

    @Test
    void conversationTranscript_noMessages_empty() {
        assertThat(service().conversationTranscript(List.of())).isEmpty();
    }

    @Test
    void summarySystem_mentionsFormatAndFallback() {
        assertThat(CoachService.SPANISH_CONVERSATION_SUMMARY_SYSTEM)
                .contains("===CORRECCIONES===", "→", "—");
    }
}
