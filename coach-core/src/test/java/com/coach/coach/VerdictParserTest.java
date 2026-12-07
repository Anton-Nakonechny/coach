package com.coach.coach;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.coach.coach.VerdictParser.VerdictItem;
import com.coach.coach.VerdictParser.Verdicts;
import com.coach.language.LanguageProfile;

import static org.assertj.core.api.Assertions.assertThat;

class VerdictParserTest {

    @Test
    void parse_spanishMarkers_stripsBlockAndMapsGrades() {
        var verdicts = VerdictParser.parse("""
                Bien hecho.
                ===EVALUACIÓN===
                (caber) CORRECTO
                (cavar, pala) parcial
                (cráneo) INCORRECTO
                (x) QUIZÁS""", LanguageProfile.SPANISH.markers());

        assertThat(verdicts).isEqualTo(new Verdicts("Bien hecho.", List.of(
                new VerdictItem("caber", "GOOD"),
                new VerdictItem("cavar, pala", "HARD"),
                new VerdictItem("cráneo", "AGAIN"))));
    }

    @Test
    void parse_explicitMarkers_usesTheirMarkerGradesAndPlaceholder() {
        var markers = ConversationReplyParserTest.OTHER;

        var verdicts = VerdictParser.parse("===VERDICT===\n(fit) correct\n(dig) CORRECTO", markers);

        assertThat(verdicts).isEqualTo(new Verdicts("Done.", List.of(new VerdictItem("fit", "GOOD"))));
    }

    @Test
    void parse_explicitMarkers_ignoresAnotherLanguagesMarker() {
        var answer = "Bien.\n===EVALUACIÓN===\n(caber) CORRECTO";

        assertThat(VerdictParser.parse(answer, ConversationReplyParserTest.OTHER))
                .isEqualTo(new Verdicts(answer, List.of()));
    }
}
