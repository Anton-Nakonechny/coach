package com.coach.coach;

import org.junit.jupiter.api.Test;

import com.coach.dto.SummaryItem;

import static org.assertj.core.api.Assertions.assertThat;

class ConversationSummaryParserTest {

    @Test
    void parse_usersExample_eightItemsWithPracticePhrases() {
        var answer = """
                la cantidad calorías → la cantidad de calorías
                no me da ganas comer algo dulce → no me dan ganas de comer algo dulce
                cuando como bastante proteínas → cuando como mucha proteína
                tener mono de algo — tener muchísimas ganas de algo
                refería de frase → me refería a la frase
                son las tres de madruga → son las tres de la madrugada
                estoy desarrollando a ti misma una app → estoy desarrollando una app
                tener una conversación con inteligencia artificial → mantener una conversación con una inteligencia artificial
                """;

        var items = ConversationSummaryParser.parse(answer);

        assertThat(items).extracting(SummaryItem::phrase).containsExactly(
                "la cantidad de calorías",
                "no me dan ganas de comer algo dulce",
                "cuando como mucha proteína",
                "tener mono de algo",
                "me refería a la frase",
                "son las tres de la madrugada",
                "estoy desarrollando una app",
                "mantener una conversación con una inteligencia artificial");
        assertThat(items.get(0)).isEqualTo(
                new SummaryItem("la cantidad calorías", "la cantidad de calorías", null));
        assertThat(items.get(3)).isEqualTo(
                new SummaryItem(null, "tener mono de algo", "tener muchísimas ganas de algo"));
    }

    @Test
    void parse_asciiArrowListMarkersAndMasNatural_normalized() {
        var answer = """
                - yo he ido -> más natural: fui
                • la problema → el problema
                """;

        var items = ConversationSummaryParser.parse(answer);

        assertThat(items).containsExactly(
                new SummaryItem("yo he ido", "fui", null),
                new SummaryItem("la problema", "el problema", null));
    }

    @Test
    void parse_numberedLinesAndHyphenSeparators_expressions() {
        var answer = "1. echar de menos - to miss\n2) estar en las nubes – estar distraído";

        var items = ConversationSummaryParser.parse(answer);

        assertThat(items).containsExactly(
                new SummaryItem(null, "echar de menos", "to miss"),
                new SummaryItem(null, "estar en las nubes", "estar distraído"));
    }

    @Test
    void parse_correctionWithTrailingExplanation_explanationDropped() {
        var items = ConversationSummaryParser.parse("la problema → el problema — es masculino");

        assertThat(items).containsExactly(new SummaryItem("la problema", "el problema", null));
    }

    @Test
    void parse_duplicatesIgnoringCaseAndAccents_keepsFirst() {
        var answer = "a → Está bien\nb → esta bien\nestá bien — it is fine";

        var items = ConversationSummaryParser.parse(answer);

        assertThat(items).containsExactly(new SummaryItem("a", "Está bien", null));
    }

    @Test
    void parse_blankLinesAndGarbage_empty() {
        assertThat(ConversationSummaryParser.parse("\n   \nsolo texto sin separador\n→\n -> x")).isEmpty();
        assertThat(ConversationSummaryParser.parse("")).isEmpty();
        assertThat(ConversationSummaryParser.parse(null)).isEmpty();
    }

    @Test
    void parse_hyphenInsideWord_notASeparator() {
        assertThat(ConversationSummaryParser.parse("anti-estrés")).isEmpty();
    }
}
