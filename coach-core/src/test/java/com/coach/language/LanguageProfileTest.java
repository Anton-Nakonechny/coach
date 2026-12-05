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
}
