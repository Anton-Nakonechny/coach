package com.coach.language;

import org.junit.jupiter.api.Test;

import com.coach.model.CoachType;

import static org.assertj.core.api.Assertions.assertThat;

class LanguageProfileTest {

    @Test
    void forType_spanish_spanishProfile() {
        assertThat(LanguageProfile.forType(CoachType.SPANISH)).contains(LanguageProfile.SPANISH);
    }

    @Test
    void forType_spanishConversation_spanishProfile() {
        assertThat(LanguageProfile.forType(CoachType.SPANISH_CONVERSATION)).contains(LanguageProfile.SPANISH);
    }

    @Test
    void forType_nonLanguageCoach_empty() {
        assertThat(LanguageProfile.forType(CoachType.JAVA)).isEmpty();
        assertThat(LanguageProfile.forType(CoachType.NONE)).isEmpty();
    }

    @Test
    void spanish_codesAndMarkers_unchanged() {
        var spanish = LanguageProfile.SPANISH;

        assertThat(spanish.key()).isEqualTo("spanish");
        assertThat(spanish.studyLang()).isEqualTo("es");
        assertThat(spanish.refLang()).isEqualTo("en");
        assertThat(spanish.region()).isEqualTo("ES-Spain");
        assertThat(spanish.markers().verdict()).isEqualTo("===EVALUACIÓN===");
        assertThat(spanish.markers().corrections()).isEqualTo("===CORRECCIONES===");
        assertThat(spanish.markers().topic()).isEqualTo("===TEMA===");
    }

    @Test
    void forType_english_englishProfile() {
        assertThat(LanguageProfile.forType(CoachType.ENGLISH)).contains(LanguageProfile.ENGLISH);
    }

    @Test
    void forType_englishConversation_englishProfile() {
        assertThat(LanguageProfile.forType(CoachType.ENGLISH_CONVERSATION)).contains(LanguageProfile.ENGLISH);
    }

    @Test
    void all_spanishThenEnglish() {
        assertThat(LanguageProfile.ALL).containsExactly(LanguageProfile.SPANISH, LanguageProfile.ENGLISH);
    }

    @Test
    void english_codesLabelsAndMarkers() {
        var english = LanguageProfile.ENGLISH;

        assertThat(english.key()).isEqualTo("english");
        assertThat(english.coachType()).isEqualTo(CoachType.ENGLISH);
        assertThat(english.conversationType()).isEqualTo(CoachType.ENGLISH_CONVERSATION);
        assertThat(english.studyLang()).isEqualTo("en");
        assertThat(english.refLang()).isEqualTo("uk");
        assertThat(english.region()).isNull();
        assertThat(english.flag()).isEqualTo("🇬🇧");
        assertThat(english.label()).isEqualTo("English");
        assertThat(english.vocabularyLabel()).isEqualTo("Vocabulary");
        assertThat(english.conversationLabel()).isEqualTo("Conversation");
        assertThat(english.topicsDir()).isEqualTo("English");
        assertThat(english.topicFilePrefix()).isEqualTo("topics-");
        assertThat(english.markers().verdict()).isEqualTo("===VERDICT===");
        assertThat(english.markers().grades())
                .containsEntry("CORRECT", "GOOD").containsEntry("PARTIAL", "HARD").containsEntry("INCORRECT", "AGAIN");
        assertThat(english.markers().verdictPlaceholder()).isEqualTo("Review complete.");
        assertThat(english.markers().corrections()).isEqualTo("===CORRECTIONS===");
        assertThat(english.markers().topic()).isEqualTo("===TOPIC===");
    }

    @Test
    void english_promptsUseItsOwnMarkersNotSpanishOnes() {
        var prompts = LanguageProfile.ENGLISH.prompts();

        assertThat(prompts.verdictInstruction()).contains("===VERDICT===", "CORRECT", "PARTIAL", "INCORRECT")
                .doesNotContain("EVALUACIÓN");
        assertThat(prompts.conversationPersona()).contains("===CORRECTIONS===", "===TOPIC===", "more natural:")
                .doesNotContain("CORRECCIONES", "TEMA");
        assertThat(prompts.conversationSummary()).contains("===CORRECTIONS===", "→", "—");
        assertThat(prompts.conversationOpening()).isEqualTo("Start the conversation.");
        assertThat(prompts.studentLabel()).isEqualTo("Student");
        assertThat(prompts.tutorLabel()).isEqualTo("Tutor");
    }
}
