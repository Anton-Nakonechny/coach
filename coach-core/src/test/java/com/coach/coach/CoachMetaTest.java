package com.coach.coach;

import org.junit.jupiter.api.Test;

import com.coach.model.CoachType;

import static org.assertj.core.api.Assertions.assertThat;

class CoachMetaTest {

    @Test
    void preview_spanishConversationWithoutTopic_flagAndConversacion() {
        var meta = new CoachMeta(CoachType.SPANISH_CONVERSATION, null, null);

        assertThat(meta.preview()).isEqualTo("🇪🇸 Conversación");
    }

    @Test
    void preview_spanishConversationWithTopic_flagMicAndTopic() {
        var meta = new CoachMeta(CoachType.SPANISH_CONVERSATION, null, "Trabajo remoto");

        assertThat(meta.preview()).isEqualTo("🇪🇸 🎤 Trabajo remoto");
    }

    @Test
    void shortLabel_spanishConversation_espanol() {
        assertThat(CoachType.SPANISH_CONVERSATION.shortLabel()).isEqualTo("Español");
        assertThat(CoachType.fromValue("spanish-conversation")).isEqualTo(CoachType.SPANISH_CONVERSATION);
    }
}
