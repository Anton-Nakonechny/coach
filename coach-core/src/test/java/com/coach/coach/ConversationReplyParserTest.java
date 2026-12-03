package com.coach.coach;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.coach.coach.ConversationReplyParser.ConversationReply;
import com.coach.dto.CorrectionItem;

import static org.assertj.core.api.Assertions.assertThat;

class ConversationReplyParserTest {

    @Test
    void parse_noMarkers_returnsAnswerUnchangedNoCorrectionsNoTopic() {
        var answer = "¡Hola! ¿Qué tal tu día?";

        var reply = ConversationReplyParser.parse(answer);

        assertThat(reply).isEqualTo(new ConversationReply(answer, List.of(), null));
    }

    @Test
    void parse_correctionsAndTopic_stripsBothBlocksAndReturnsItemsAndTopic() {
        var answer = """
                ¡Qué bien! ¿Y cómo fuiste al trabajo?

                ===CORRECCIONES===
                Ayer yo he ido → Ayer fui — con «ayer» se usa el indefinido
                la problema → el problema — «problema» es masculino
                ===TEMA===
                Trabajo remoto
                """;

        var reply = ConversationReplyParser.parse(answer);

        assertThat(reply.spokenText()).isEqualTo("¡Qué bien! ¿Y cómo fuiste al trabajo?");
        assertThat(reply.corrections()).containsExactly(
                new CorrectionItem("Ayer yo he ido", "Ayer fui", "con «ayer» se usa el indefinido"),
                new CorrectionItem("la problema", "el problema", "«problema» es masculino"));
        assertThat(reply.topic()).isEqualTo("Trabajo remoto");
    }

    @Test
    void parse_topicOnly_returnsTopicAndNoCorrections() {
        var reply = ConversationReplyParser.parse("¿Te gusta viajar?\n===TEMA===\nViajes");

        assertThat(reply).isEqualTo(new ConversationReply("¿Te gusta viajar?", List.of(), "Viajes"));
    }

    @Test
    void parse_asciiArrowAndDashVariants_parsed() {
        var answer = """
                Vale.
                ===CORRECCIONES===
                yo soy cansado -> yo estoy cansado - estado temporal
                muy mucho → mucho – sobra «muy»
                la agua → el agua — sustantivo con a tónica
                ===TEMA===
                Salud
                """;

        var reply = ConversationReplyParser.parse(answer);

        assertThat(reply.corrections()).containsExactly(
                new CorrectionItem("yo soy cansado", "yo estoy cansado", "estado temporal"),
                new CorrectionItem("muy mucho", "mucho", "sobra «muy»"),
                new CorrectionItem("la agua", "el agua", "sustantivo con a tónica"));
    }

    @Test
    void parse_malformedCorrectionLines_skipped() {
        var answer = """
                Vale.
                ===CORRECCIONES===
                esto no tiene flecha
                → sin original — nada
                sin corregido → — nada

                bueno → buen — apócope delante del sustantivo
                ===TEMA===
                Comida
                """;

        var reply = ConversationReplyParser.parse(answer);

        assertThat(reply.corrections()).containsExactly(
                new CorrectionItem("bueno", "buen", "apócope delante del sustantivo"));
    }

    @Test
    void parse_lineWithoutExplanation_itemWithNullExplanation() {
        var reply = ConversationReplyParser.parse("Vale.\n===CORRECCIONES===\nyo sabo → yo sé\n===TEMA===\nVerbos");

        assertThat(reply.corrections()).containsExactly(new CorrectionItem("yo sabo", "yo sé", null));
    }

    @Test
    void parse_correctionsWithoutTopic_correctionsRunToEnd() {
        var reply = ConversationReplyParser.parse("Vale.\n===CORRECCIONES===\nyo sabo → yo sé — irregular");

        assertThat(reply).isEqualTo(new ConversationReply(
                "Vale.", List.of(new CorrectionItem("yo sabo", "yo sé", "irregular")), null));
    }

    @Test
    void parse_messyTopicLine_cleanedToTwoWordsCapitalised() {
        var reply = ConversationReplyParser.parse("Vale.\n===TEMA===\n\n\"«trabajo remoto en equipo».\"");

        assertThat(reply.topic()).isEqualTo("Trabajo remoto");
    }

    @Test
    void parse_threeWordTopic_dropsDanglingFunctionWord() {
        var reply = ConversationReplyParser.parse("Vale.\n===TEMA===\nSoledad en casa");

        assertThat(reply.topic()).isEqualTo("Soledad");
    }

    @Test
    void parse_topicWithPrefixAndEmoji_cleaned() {
        var reply = ConversationReplyParser.parse("Vale.\n===TEMA===\nTEMA: 🏖️ vacaciones!");

        assertThat(reply.topic()).isEqualTo("Vacaciones");
    }

    @Test
    void parse_longTopic_cappedAtThirtyCharacters() {
        var reply = ConversationReplyParser.parse("Vale.\n===TEMA===\nElectrodomésticos extraordinariamente");

        assertThat(reply.topic()).hasSizeLessThanOrEqualTo(30).startsWith("Electrodomésticos");
    }

    @Test
    void parse_blankTopic_null() {
        var reply = ConversationReplyParser.parse("Vale.\n===TEMA===\n  \n«».");

        assertThat(reply.topic()).isNull();
    }

    @Test
    void parse_blocksOnly_returnsPlaceholderSpokenText() {
        var reply = ConversationReplyParser.parse("===CORRECCIONES===\na → b — c\n===TEMA===\nViajes");

        assertThat(reply.spokenText()).isEqualTo(ConversationReplyParser.NO_SPOKEN_TEXT_PLACEHOLDER);
        assertThat(reply.corrections()).hasSize(1);
        assertThat(reply.topic()).isEqualTo("Viajes");
    }

    @Test
    void parse_topicMarkerMidLine_splitsSpokenTextFromTopic() {
        var reply = ConversationReplyParser.parse("¿Te gusta viajar? ===TEMA=== Viajes");

        assertThat(reply).isEqualTo(new ConversationReply("¿Te gusta viajar?", List.of(), "Viajes"));
    }

    @Test
    void parse_markersWithInnerSpacesEmphasisAndLowercase_recognised() {
        var answer = """
                Vale, ¿y después?
                **=== Correcciones ===**
                yo sabo → yo sé — irregular
                == tema ==
                Verbos
                """;

        var reply = ConversationReplyParser.parse(answer);

        assertThat(reply).isEqualTo(new ConversationReply(
                "Vale, ¿y después?", List.of(new CorrectionItem("yo sabo", "yo sé", "irregular")), "Verbos"));
    }

    @Test
    void parse_moreNaturalCorrection_stripsLabelFromCorrected() {
        var reply = ConversationReplyParser.parse(
                "Vale.\n===CORRECCIONES===\nestoy bien → más natural: todo bien — más coloquial\n===TEMA===\nSaludos");

        assertThat(reply.corrections()).containsExactly(
                new CorrectionItem("estoy bien", "todo bien", "más coloquial"));
    }

    @Test
    void parse_nullOrEmpty_neverThrows() {
        assertThat(ConversationReplyParser.parse(null).spokenText())
                .isEqualTo(ConversationReplyParser.NO_SPOKEN_TEXT_PLACEHOLDER);
        assertThat(ConversationReplyParser.parse("").corrections()).isEmpty();
    }
}
