package com.coach.noam;

import com.coach.config.AppConfig;
import com.coach.language.LanguageProfile;
import com.coach.model.CoachType;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Exercises {@link NoamGateway}'s real {@link java.net.http.HttpClient} against an
 * in-process JDK {@link HttpServer} on an ephemeral port — verifying the PUT/POST
 * URL and JSON body shapes, chunking at 500 ids, and non-2xx mapping to
 * {@link NoamUnavailableException}. Mirrors
 * {@code coach-core/src/test/java/com/coach/docs/DocFetchGatewayTest.java}.
 */
class NoamGatewayTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private HttpServer server;
    private int port;
    private NoamGateway gateway;
    private final List<RecordedRequest> requests = new CopyOnWriteArrayList<>();

    private static final NoamCaller LEGACY = new NoamCaller.Legacy();
    private static final NoamCaller TOKEN = new NoamCaller.Token("t");

    private static final LanguageProfile ES = LanguageProfile.SPANISH;

    /** A second study language (en, glossed in uk, no region) to prove nothing is hardcoded to es. */
    private static final LanguageProfile EN_UK = new LanguageProfile("english", CoachType.NONE, CoachType.NONE,
            "en", "uk", null, "🇬🇧", "English", "Vocabulary", "Conversation", "English", "topics-",
            ES.prompts(), ES.markers());

    private record RecordedRequest(String method, String path, String query, JsonNode body, String authorization) { }

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        port = server.getAddress().getPort();
        server.start();
        var config = new AppConfig(null, 0, null, null, null, null, null,
                new AppConfig.Noam("http://localhost:" + port, "profile-1", "user-1", Map.of()), null);
        gateway = new NoamGateway(config, mapper);
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
        gateway.close();
    }

    private void respond(HttpExchange exchange, int status, String body) throws IOException {
        var bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (var out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private void recordAndRespond(String path, int status, String responseBody) {
        server.createContext(path, exchange -> {
            byte[] requestBytes = exchange.getRequestBody().readAllBytes();
            JsonNode node = requestBytes.length == 0 ? null : mapper.readTree(requestBytes);
            requests.add(new RecordedRequest(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                    exchange.getRequestURI().getQuery(), node,
                    exchange.getRequestHeaders().getFirst("Authorization")));
            respond(exchange, status, responseBody);
        });
    }

    private NoamGateway gatewayWith(String baseUrl, String userId) {
        var config = new AppConfig(null, 0, null, null, null, null, null,
                new AppConfig.Noam(baseUrl, "profile-1", userId, Map.of()), null);
        return new NoamGateway(config, mapper);
    }

    @Test
    void setLexemeStatesSendsPutWithLexemeIdsStateAndManualBulkSource() {
        recordAndRespond("/users/user-1/lexeme-states", 200, "{\"updated\":2}");

        gateway.setLexemeStates(LEGACY, ES, List.of("id1", "id2"), "KNOWN");

        assertThat(requests).hasSize(1);
        var req = requests.get(0);
        assertThat(req.method()).isEqualTo("PUT");
        assertThat(req.path()).isEqualTo("/users/user-1/lexeme-states");
        assertThat(req.body().get("lexemeIds")).extracting(JsonNode::asText).containsExactly("id1", "id2");
        assertThat(req.body().get("state").asText()).isEqualTo("KNOWN");
        assertThat(req.body().get("source").asText()).isEqualTo("MANUAL_BULK");
    }

    @Test
    void setLexemeStatesChunksAt500Ids() {
        recordAndRespond("/users/user-1/lexeme-states", 200, "{\"updated\":1}");
        List<String> ids = IntStream.range(0, 601).mapToObj(i -> "id" + i).collect(Collectors.toCollection(ArrayList::new));

        gateway.setLexemeStates(LEGACY, ES, ids, "IGNORED");

        assertThat(requests).hasSize(2);
        assertThat(requests.get(0).body().get("lexemeIds")).hasSize(500);
        assertThat(requests.get(1).body().get("lexemeIds")).hasSize(101);
        var allSent = new ArrayList<String>();
        requests.forEach(r -> r.body().get("lexemeIds").forEach(n -> allSent.add(n.asText())));
        assertThat(allSent).containsExactlyInAnyOrderElementsOf(ids);
    }

    @Test
    void setLexemeStatesWithEmptyListIsANoOp() {
        gateway.setLexemeStates(LEGACY, ES, List.of(), "KNOWN");

        assertThat(requests).isEmpty();
    }

    @Test
    void recordReviewSendsPostWithLexemeIdGradeAndExamSource() {
        recordAndRespond("/users/user-1/reviews", 200, "{\"lexemeId\":\"id1\"}");

        gateway.recordReview(LEGACY, ES, "id1", "GOOD");

        assertThat(requests).hasSize(1);
        var req = requests.get(0);
        assertThat(req.method()).isEqualTo("POST");
        assertThat(req.path()).isEqualTo("/users/user-1/reviews");
        assertThat(req.body().get("lexemeId").asText()).isEqualTo("id1");
        assertThat(req.body().get("grade").asText()).isEqualTo("GOOD");
        assertThat(req.body().get("source").asText()).isEqualTo("EXAM");
    }

    @Test
    void setLexemeStates_tokenCaller_putsToMeWithBearerHeader() {
        recordAndRespond("/me/lexeme-states", 200, "{\"updated\":1}");

        gateway.setLexemeStates(TOKEN, ES, List.of("id1"), "KNOWN");

        assertThat(requests).hasSize(1);
        var req = requests.get(0);
        assertThat(req.method()).isEqualTo("PUT");
        assertThat(req.path()).isEqualTo("/me/lexeme-states");
        assertThat(req.authorization()).isEqualTo("Bearer t");
        assertThat(req.body().get("state").asText()).isEqualTo("KNOWN");
    }

    @Test
    void recordReview_tokenCaller_postsToMeReviewsWithBearerHeader() {
        recordAndRespond("/me/reviews", 200, "{\"lexemeId\":\"id1\"}");

        gateway.recordReview(TOKEN, ES, "id1", "GOOD");

        assertThat(requests).hasSize(1);
        var req = requests.get(0);
        assertThat(req.method()).isEqualTo("POST");
        assertThat(req.path()).isEqualTo("/me/reviews");
        assertThat(req.authorization()).isEqualTo("Bearer t");
        assertThat(req.body().get("grade").asText()).isEqualTo("GOOD");
    }

    @Test
    void legacyCaller_sendsNoAuthorizationHeader() {
        recordAndRespond("/users/user-1/reviews", 200, "{}");

        gateway.recordReview(LEGACY, ES, "id1", "GOOD");

        assertThat(requests.get(0).authorization()).isNull();
    }

    @Test
    void recordReview_tokenCallerRejectedWith401_throwsNoamUnauthorizedException() {
        recordAndRespond("/me/reviews", 401, "bad token");

        assertThatThrownBy(() -> gateway.recordReview(TOKEN, ES, "id1", "GOOD"))
                .isInstanceOf(NoamUnauthorizedException.class);
    }

    @Test
    void setLexemeStates_tokenCallerRejectedWith401_throwsNoamUnauthorizedException() {
        recordAndRespond("/me/lexeme-states", 401, "bad token");

        assertThatThrownBy(() -> gateway.setLexemeStates(TOKEN, ES, List.of("id1"), "KNOWN"))
                .isInstanceOf(NoamUnauthorizedException.class);
    }

    private static final String ME_WITH_SPANISH = """
            {"userId":"u","profiles":[{"profileId":"p-de","studyLang":"de","refLang":"en"},\
            {"profileId":"p-es","studyLang":"es","refLang":"en"}]}""";

    @Test
    void isAvailable_tokenCallerWithSpanishProfile_probesMeWithBearerAndReturnsTrue() {
        recordAndRespond("/me", 200, ME_WITH_SPANISH);
        var blankUserGateway = gatewayWith("http://localhost:" + port, "");

        assertThat(blankUserGateway.isAvailable(TOKEN, ES)).isTrue();

        assertThat(requests).hasSize(1);
        assertThat(requests.get(0).path()).isEqualTo("/me");
        assertThat(requests.get(0).authorization()).isEqualTo("Bearer t");
        blankUserGateway.close();
    }

    @Test
    void isAvailable_tokenCallerWithoutSpanishProfile_returnsFalse() {
        recordAndRespond("/me", 200, """
                {"userId":"u","profiles":[{"profileId":"p-en","studyLang":"en","refLang":"uk"}]}""");

        assertThat(gateway.isAvailable(TOKEN, ES)).isFalse();
    }

    @Test
    void isAvailable_tokenCallerUnknownToNoam_returnsFalse() {
        recordAndRespond("/me", 404, "{}");

        assertThat(gateway.isAvailable(TOKEN, ES)).isFalse();
    }

    @Test
    void isAvailable_tokenCallerRejectedWith401_returnsFalse() {
        recordAndRespond("/me", 401, "{}");

        assertThat(gateway.isAvailable(TOKEN, ES)).isFalse();
    }

    @Test
    void isAvailable_tokenCallerMalformedMe_returnsFalse() {
        recordAndRespond("/me", 200, "not json");

        assertThat(gateway.isAvailable(TOKEN, ES)).isFalse();
    }

    @Test
    void isAvailable_sameTokenWithinTtl_doesNotProbeAgain() {
        recordAndRespond("/me", 200, ME_WITH_SPANISH);

        gateway.isAvailable(TOKEN, ES);
        gateway.isAvailable(TOKEN, ES);

        assertThat(requests).hasSize(1);
    }

    @Test
    void isAvailable_anotherToken_probesForThatCaller() {
        recordAndRespond("/me", 200, ME_WITH_SPANISH);

        gateway.isAvailable(TOKEN, ES);
        gateway.isAvailable(new NoamCaller.Token("t2"), ES);

        assertThat(requests).extracting(RecordedRequest::authorization).containsExactly("Bearer t", "Bearer t2");
    }

    @Test
    void isAvailable_legacyOutcome_isNotReusedForTokenCaller() {
        recordAndRespond("/documents", 200, "[]");
        recordAndRespond("/me", 404, "{}");

        assertThat(gateway.isAvailable(LEGACY, ES)).isTrue();
        assertThat(gateway.isAvailable(TOKEN, ES)).isFalse();
    }

    @Test
    void serverErrorStatusThrowsNoamUnavailableException() {
        recordAndRespond("/users/user-1/lexeme-states", 500, "boom");

        assertThatThrownBy(() -> gateway.setLexemeStates(LEGACY, ES, List.of("id1"), "KNOWN"))
                .isInstanceOf(NoamUnavailableException.class);
    }

    @Test
    void connectionFailureThrowsNoamUnavailableException() {
        server.stop(0);

        assertThatThrownBy(() -> gateway.setLexemeStates(LEGACY, ES, List.of("id1"), "KNOWN"))
                .isInstanceOf(NoamUnavailableException.class);
    }

    @Test
    void blankBaseUrlThrowsNoamUnavailableExceptionInsteadOfIllegalArgumentException() {
        var config = new AppConfig(null, 0, null, null, null, null, null,
                new AppConfig.Noam("", "profile-1", "user-1", Map.of()), null);
        var unconfiguredGateway = new NoamGateway(config, mapper);

        assertThatThrownBy(() -> unconfiguredGateway.setLexemeStates(LEGACY, ES, List.of("id1"), "KNOWN"))
                .isInstanceOf(NoamUnavailableException.class);
        assertThatThrownBy(() -> unconfiguredGateway.recordReview(LEGACY, ES, "id1", "GOOD"))
                .isInstanceOf(NoamUnavailableException.class);

        unconfiguredGateway.close();
    }

    @Test
    void isAvailable_blankBaseUrl_returnsFalseWithoutRequest() {
        recordAndRespond("/documents", 200, "[]");
        var unconfiguredGateway = gatewayWith("", "user-1");

        assertThat(unconfiguredGateway.isAvailable(LEGACY, ES)).isFalse();

        assertThat(requests).isEmpty();
        unconfiguredGateway.close();
    }

    @Test
    void isAvailable_blankUserId_returnsFalseWithoutRequest() {
        recordAndRespond("/documents", 200, "[]");
        var unconfiguredGateway = gatewayWith("http://localhost:" + port, "");

        assertThat(unconfiguredGateway.isAvailable(LEGACY, ES)).isFalse();

        assertThat(requests).isEmpty();
        unconfiguredGateway.close();
    }

    @Test
    void isAvailable_probeReturns200_returnsTrue() {
        recordAndRespond("/documents", 200, "[]");

        assertThat(gateway.isAvailable(LEGACY, ES)).isTrue();

        assertThat(requests).hasSize(1);
        var req = requests.get(0);
        assertThat(req.method()).isEqualTo("GET");
        assertThat(req.path()).isEqualTo("/documents");
        assertThat(req.query()).isEqualTo("language=es");
    }

    @Test
    void isAvailable_probeReturns500_returnsFalse() {
        recordAndRespond("/documents", 500, "boom");

        assertThat(gateway.isAvailable(LEGACY, ES)).isFalse();
    }

    @Test
    void isAvailable_serverDown_returnsFalse() {
        server.stop(0);

        assertThat(gateway.isAvailable(LEGACY, ES)).isFalse();
    }

    @Test
    void isAvailable_secondCallWithinTtl_doesNotProbeAgain() {
        recordAndRespond("/documents", 200, "[]");

        gateway.isAvailable(LEGACY, ES);
        gateway.isAvailable(LEGACY, ES);

        assertThat(requests).hasSize(1);
    }

    @Test
    void createLexemes_emptyList_makesNoRequest() {
        assertThat(gateway.createLexemes(ES, List.of())).isEmpty();

        assertThat(requests).isEmpty();
    }

    @Test
    void createLexemes_allSucceed_returnsIdsInRequestOrder() {
        recordAndRespond("/lexemes", 201, """
                {"lexemes": [
                    {"lexemeId": "id-a", "created": true, "displayText": "a"},
                    {"lexemeId": "id-b", "created": true, "displayText": "b"},
                    {"lexemeId": "id-c", "created": false, "displayText": "c"}
                ], "failed": []}
                """);

        var ids = gateway.createLexemes(ES, List.of(
                new LexemeDraft("a", null), new LexemeDraft("b", null), new LexemeDraft("c", null)));

        assertThat(ids).containsExactly("id-a", "id-b", "id-c");
        assertThat(requests).hasSize(1);
        assertThat(requests.get(0).method()).isEqualTo("POST");
        assertThat(requests.get(0).path()).isEqualTo("/lexemes");
    }

    @Test
    void createLexemes_oneFailedEntry_returnsNullInThatSlot() {
        recordAndRespond("/lexemes", 200, """
                {"lexemes": [
                    {"lexemeId": "id-a", "created": true, "displayText": "a"},
                    {"lexemeId": "id-c", "created": true, "displayText": "c"}
                ], "failed": [{"surface": "b", "reason": "not a word"}]}
                """);

        var ids = gateway.createLexemes(ES, List.of(
                new LexemeDraft("a", null), new LexemeDraft("b", null), new LexemeDraft("c", null)));

        assertThat(ids).containsExactly("id-a", null, "id-c");
    }

    @Test
    void createLexemes_countsDoNotAddUp_returnsAllNulls() {
        recordAndRespond("/lexemes", 201, """
                {"lexemes": [
                    {"lexemeId": "id-a", "created": true, "displayText": "a"},
                    {"lexemeId": "id-b", "created": true, "displayText": "b"}
                ], "failed": []}
                """);

        var ids = gateway.createLexemes(ES, List.of(
                new LexemeDraft("a", null), new LexemeDraft("b", null), new LexemeDraft("c", null)));

        assertThat(ids).containsExactly(null, null, null);
    }

    @Test
    void createLexemes_nonSuccessStatus_returnsNullsWithoutThrowing() {
        recordAndRespond("/lexemes", 422, "{\"message\":\"not a word\"}");

        var ids = gateway.createLexemes(ES, List.of(new LexemeDraft("a", null), new LexemeDraft("b", null)));

        assertThat(ids).containsExactly(null, null);
    }

    @Test
    void createLexemes_blankTranslation_omitsTranslationButSendsRefLanguage() {
        recordAndRespond("/lexemes", 201, """
                {"lexemes": [{"lexemeId": "id-a", "created": true, "displayText": "a"}], "failed": []}
                """);

        gateway.createLexemes(ES, List.of(new LexemeDraft("a", "  ")));

        var item = requests.get(0).body().get("lexemes").get(0);
        assertThat(item.has("translation")).isFalse();
        // noam auto-fills the gloss in the student's reference language, never its own default.
        assertThat(item.get("refLanguage").asText()).isEqualTo("en");
        assertThat(item.get("surface").asText()).isEqualTo("a");
        assertThat(item.get("language").asText()).isEqualTo("es");
        assertThat(item.get("register").asText()).isEqualTo("NEUTRAL");
        assertThat(item.get("region").asText()).isEqualTo("ES-Spain");
    }

    @Test
    void createLexemes_sendsRefLanguageEn() {
        recordAndRespond("/lexemes", 201, """
                {"lexemes": [{"lexemeId": "id-a", "created": true, "displayText": "a"}], "failed": []}
                """);

        gateway.createLexemes(ES, List.of(new LexemeDraft("avestruz", "ostrich")));

        var item = requests.get(0).body().get("lexemes").get(0);
        assertThat(item.get("translation").asText()).isEqualTo("ostrich");
        assertThat(item.get("refLanguage").asText()).isEqualTo("en");
    }

    @Test
    void createLexemes_moreThanChunkSize_splitsIntoSeveralRequests() {
        server.createContext("/lexemes", exchange -> {
            byte[] requestBytes = exchange.getRequestBody().readAllBytes();
            JsonNode node = mapper.readTree(requestBytes);
            requests.add(new RecordedRequest(exchange.getRequestMethod(), exchange.getRequestURI().getPath(),
                    exchange.getRequestURI().getQuery(), node,
                    exchange.getRequestHeaders().getFirst("Authorization")));

            var responseLexemes = new ArrayList<String>();
            node.get("lexemes").forEach(item -> {
                var surface = item.get("surface").asText();
                responseLexemes.add(String.format(
                        "{\"lexemeId\": \"id-%s\", \"created\": true, \"displayText\": \"%s\"}", surface, surface));
            });
            var responseBody = "{\"lexemes\": [" + String.join(",", responseLexemes) + "], \"failed\": []}";
            respond(exchange, 201, responseBody);
        });
        var drafts = IntStream.range(0, 30)
                .mapToObj(i -> new LexemeDraft("word" + i, null))
                .collect(Collectors.toCollection(ArrayList::new));

        var ids = gateway.createLexemes(ES, drafts);

        assertThat(requests).hasSize(2);
        assertThat(requests.get(0).body().get("lexemes")).hasSize(25);
        assertThat(requests.get(1).body().get("lexemes")).hasSize(5);
        assertThat(ids).containsExactlyElementsOf(
                IntStream.range(0, 30).mapToObj(i -> "id-word" + i).toList());
    }

    @Test
    void createLexemes_verdictDraftOfAnotherLanguage_sendsItsLanguageRefLanguageAndNoRegion() {
        recordAndRespond("/lexemes", 201, """
                {"lexemes": [{"lexemeId": "id-a", "created": true, "displayText": "a"}], "failed": []}
                """);

        gateway.createLexemes(EN_UK, List.of(new LexemeDraft("borrow", null)));

        var item = requests.get(0).body().get("lexemes").get(0);
        assertThat(item.get("language").asText()).isEqualTo("en");
        assertThat(item.get("refLanguage").asText()).isEqualTo("uk");
        assertThat(item.has("translation")).isFalse();
        assertThat(item.has("region")).isFalse();
    }

    @Test
    void profileStatus_tokenCallerWithEsEnProfile_present() {
        recordAndRespond("/me", 200, ME_WITH_SPANISH);

        assertThat(gateway.profileStatus(TOKEN, ES)).isEqualTo(ProfileStatus.PRESENT);
    }

    @Test
    void profileStatus_tokenCallerWithoutEnUkProfile_absent() {
        recordAndRespond("/me", 200, ME_WITH_SPANISH);

        assertThat(gateway.profileStatus(TOKEN, EN_UK)).isEqualTo(ProfileStatus.ABSENT);
    }

    @Test
    void profileStatus_tokenCallerStudyLangMatchesButRefLangDiffers_absent() {
        recordAndRespond("/me", 200, """
                {"userId":"u","profiles":[{"profileId":"p-en","studyLang":"en","refLang":"es"}]}""");

        assertThat(gateway.profileStatus(TOKEN, EN_UK)).isEqualTo(ProfileStatus.ABSENT);
    }

    @Test
    void profileStatus_tokenCallerWithEnUkProfile_presentForEnglishOnly() {
        recordAndRespond("/me", 200, """
                {"userId":"u","profiles":[{"profileId":"p-en","studyLang":"en","refLang":"uk"}]}""");

        assertThat(gateway.profileStatus(TOKEN, EN_UK)).isEqualTo(ProfileStatus.PRESENT);
        assertThat(gateway.profileStatus(TOKEN, ES)).isEqualTo(ProfileStatus.ABSENT);
        assertThat(requests).hasSize(1);
    }

    @Test
    void profileStatus_noamUnreachable_unknownForTokenAndLegacy() {
        server.stop(0);

        assertThat(gateway.profileStatus(TOKEN, ES)).isEqualTo(ProfileStatus.UNKNOWN);
        assertThat(gateway.profileStatus(LEGACY, ES)).isEqualTo(ProfileStatus.UNKNOWN);
    }

    @Test
    void profileStatus_tokenCallerUnknownToNoam_unknown() {
        recordAndRespond("/me", 404, "{}");

        assertThat(gateway.profileStatus(TOKEN, ES)).isEqualTo(ProfileStatus.UNKNOWN);
    }

    @Test
    void profileStatus_blankBaseUrl_unknownWithoutRequest() {
        var unconfiguredGateway = gatewayWith("", "user-1");

        assertThat(unconfiguredGateway.profileStatus(TOKEN, ES)).isEqualTo(ProfileStatus.UNKNOWN);

        assertThat(requests).isEmpty();
        unconfiguredGateway.close();
    }

    private NoamGateway gatewayWithEnglishUser(String enUserId) {
        var config = new AppConfig(null, 0, null, null, null, null, null,
                new AppConfig.Noam("http://localhost:" + port, "profile-1", "user-1",
                        Map.of("en", new AppConfig.Noam.Language("profile-en", enUserId))), null);
        return new NoamGateway(config, mapper);
    }

    @Test
    void profileStatus_legacyCallerReachable_presentProbingThatLanguage() {
        recordAndRespond("/documents", 200, "[]");
        var englishGateway = gatewayWithEnglishUser("user-en");

        assertThat(englishGateway.profileStatus(LEGACY, EN_UK)).isEqualTo(ProfileStatus.PRESENT);

        assertThat(requests).extracting(RecordedRequest::query).containsExactly("language=en");
        englishGateway.close();
    }

    @Test
    void profileStatus_legacyCallerWithoutThatLanguagesUserId_unknownWithoutRequest() {
        recordAndRespond("/documents", 200, "[]");

        assertThat(gateway.profileStatus(LEGACY, EN_UK)).isEqualTo(ProfileStatus.UNKNOWN);

        assertThat(requests).isEmpty();
    }

    @Test
    void recordReview_legacyCallerOfAnotherLanguage_postsUnderThatLanguagesUserId() {
        recordAndRespond("/users/user-en/reviews", 200, "{}");
        recordAndRespond("/users/user-1/reviews", 200, "{}");
        var englishGateway = gatewayWithEnglishUser("user-en");

        englishGateway.recordReview(LEGACY, EN_UK, "id1", "GOOD");
        englishGateway.recordReview(LEGACY, ES, "id2", "GOOD");

        assertThat(requests).extracting(RecordedRequest::path).containsExactly("/users/user-en/reviews", "/users/user-1/reviews");
        englishGateway.close();
    }

    @Test
    void setLexemeStates_legacyCallerOfAnotherLanguage_putsUnderThatLanguagesUserId() {
        recordAndRespond("/users/user-en/lexeme-states", 200, "{}");
        var englishGateway = gatewayWithEnglishUser("user-en");

        englishGateway.setLexemeStates(LEGACY, EN_UK, List.of("id1"), "KNOWN");

        assertThat(requests).extracting(RecordedRequest::path).containsExactly("/users/user-en/lexeme-states");
        englishGateway.close();
    }
}
