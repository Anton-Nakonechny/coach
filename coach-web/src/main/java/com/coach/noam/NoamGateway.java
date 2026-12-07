package com.coach.noam;

import com.coach.config.AppConfig;
import com.coach.language.LanguageProfile;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

/**
 * The only class in {@code coach-web} that talks to noam, the separate vocabulary
 * platform. Write-backs go through here so noam's {@code userId} never reaches the
 * browser — reads happen browser-direct against noam, with one exception:
 * {@link #profileStatus(NoamCaller, LanguageProfile)} runs a narrow server-side probe (reachability
 * for an anonymous caller, the caller's own study profile via {@code GET /me} for a signed-in one;
 * no {@code userId} involved) so server-side callers can gate their own noam side-effects
 * synchronously before touching noam.
 *
 * <p>Modeled on {@code com.coach.docs.DocFetchGateway}: a {@link HttpClient} field
 * built once, explicit timeouts, and a narrow public surface that doubles as the
 * test seam ({@code @MockitoBean} in {@code ChatApiTest}, a real in-process
 * {@code HttpServer} in {@code NoamGatewayTest}).
 */
@Component
public class NoamGateway implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(NoamGateway.class);

    /** noam's {@code lexemeIds} maxItems for the bulk lexeme-states call. */
    private static final int MAX_CHUNK = 500;

    /** Drafts per {@code POST /lexemes} request — each item costs one sidecar call in noam. */
    private static final int LEXEME_CHUNK = 25;

    /** How long a cached probe outcome is trusted before re-probing. */
    private static final Duration PROBE_TTL = Duration.ofSeconds(60);

    /** Connect/read budget for the availability probe — runs inside a user-facing turn. */
    private static final Duration PROBE_TIMEOUT = Duration.ofSeconds(2);

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private final AppConfig.Noam config;
    private final ObjectMapper mapper;
    private final Map<String, Probe> legacyProbes = new ConcurrentHashMap<>();
    private final Map<String, MeProbe> tokenProbes = new ConcurrentHashMap<>();

    public NoamGateway(AppConfig config, ObjectMapper mapper) {
        this.config = config.noam();
        this.mapper = mapper;
    }

    private record LexemeStatesBody(List<String> lexemeIds, String state, String source) { }

    private record ReviewBody(String lexemeId, String grade, String source) { }

    private record Probe(Instant checkedAt, boolean ok) { }

    /** A {@code GET /me} outcome: the caller's {@code studyLang:refLang} pairs, or null when noam gave no answer. */
    private record MeProbe(Instant checkedAt, Set<String> languagePairs) { }

    private record CreateLexemesBody(List<LexemeItem> lexemes) { }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private record LexemeItem(String surface, String language, String translation, String refLanguage,
            String register, String region) { }

    private record CreateLexemesResponse(List<CreatedLexeme> lexemes, List<FailedLexeme> failed) { }

    private record CreatedLexeme(String lexemeId, boolean created, String displayText) { }

    private record FailedLexeme(String surface, String reason) { }

    /**
     * Whether noam side-effects for {@code profile}'s language can work for {@code caller}: exactly
     * {@link ProfileStatus#PRESENT}. Never throws; false on any doubt.
     */
    public boolean isAvailable(NoamCaller caller, LanguageProfile profile) {
        return profileStatus(caller, profile) == ProfileStatus.PRESENT;
    }

    /**
     * Whether noam holds {@code caller}'s study profile for {@code profile}'s language. A signed-in
     * caller's {@code GET /me} must list a profile matching both {@code studyLang} and
     * {@code refLang} (else ABSENT); an anonymous caller needs that language's yml user id and noam
     * reachable ({@code GET /documents?language=<studyLang>}). Unconfigured, unreachable or an
     * unusable answer is UNKNOWN. Never throws; each outcome is cached for {@link #PROBE_TTL}.
     */
    public ProfileStatus profileStatus(NoamCaller caller, LanguageProfile profile) {
        if (config.baseUrl().isBlank()) return ProfileStatus.UNKNOWN;
        if (caller instanceof NoamCaller.Token token) return tokenStatus(token.accessToken(), profile);
        if (config.userIdFor(profile.studyLang()).isBlank()) return ProfileStatus.UNKNOWN;

        var cached = legacyProbes.get(profile.studyLang());
        if (isFresh(cached) == false) {
            cached = new Probe(Instant.now(),
                    probe("/documents?language=" + profile.studyLang(), request -> request, body -> true));
            legacyProbes.put(profile.studyLang(), cached);
        }
        return cached.ok() ? ProfileStatus.PRESENT : ProfileStatus.UNKNOWN;
    }

    /** Cached per access token, so one user's outcome is never reused for another. */
    private ProfileStatus tokenStatus(String accessToken, LanguageProfile profile) {
        var cached = tokenProbes.get(accessToken);
        if (cached == null || isFresh(cached.checkedAt()) == false) {
            var pairs = new AtomicReference<Set<String>>();
            probe("/me",
                    request -> request.header("Authorization", "Bearer " + accessToken),
                    body -> {
                        pairs.set(languagePairs(body));
                        return true;
                    });
            cached = new MeProbe(Instant.now(), pairs.get());
            tokenProbes.values().removeIf(p -> isFresh(p.checkedAt()) == false);
            tokenProbes.put(accessToken, cached);
        }
        if (cached.languagePairs() == null) return ProfileStatus.UNKNOWN;
        return cached.languagePairs().contains(languagePair(profile.studyLang(), profile.refLang()))
                ? ProfileStatus.PRESENT
                : ProfileStatus.ABSENT;
    }

    private Set<String> languagePairs(String meBody) throws IOException {
        var pairs = new HashSet<String>();
        for (var profile : mapper.readTree(meBody).path("profiles"))
            pairs.add(languagePair(profile.path("studyLang").asText(), profile.path("refLang").asText()));
        return pairs;
    }

    private static String languagePair(String studyLang, String refLang) {
        return studyLang + ":" + refLang;
    }

    private static boolean isFresh(Probe cached) {
        return cached != null && isFresh(cached.checkedAt());
    }

    private static boolean isFresh(Instant checkedAt) {
        return Duration.between(checkedAt, Instant.now()).compareTo(PROBE_TTL) < 0;
    }

    @FunctionalInterface
    private interface BodyCheck {
        boolean test(String body) throws IOException;
    }

    /** GET {@code path} on the probe budget: false on a non-2xx or any failure, else {@code check} of the body. */
    private boolean probe(String path, UnaryOperator<HttpRequest.Builder> sign, BodyCheck check) {
        try {
            var request = sign.apply(HttpRequest.newBuilder(URI.create(config.baseUrl() + path)))
                    .timeout(PROBE_TIMEOUT)
                    .GET()
                    .build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            return response.statusCode() / 100 == 2 && check.test(response.body());
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Bulk-set lexeme states of {@code profile}'s language. Chunks at 500 ids (noam's maxItems).
     * No-op on an empty list.
     */
    public void setLexemeStates(NoamCaller caller, LanguageProfile profile, List<String> lexemeIds, String state) {
        if (lexemeIds.isEmpty()) return;
        for (int start = 0; start < lexemeIds.size(); start += MAX_CHUNK) {
            var chunk = lexemeIds.subList(start, Math.min(start + MAX_CHUNK, lexemeIds.size()));
            put(caller, profile, "/lexeme-states", new LexemeStatesBody(chunk, state, "MANUAL_BULK"));
        }
    }

    /** Record one review event of a {@code profile}-language lexeme. */
    public void recordReview(NoamCaller caller, LanguageProfile profile, String lexemeId, String grade) {
        post(caller, profile, "/reviews", new ReviewBody(lexemeId, grade, "EXAM"));
    }

    /**
     * Upsert {@code drafts} in noam and return their lexeme ids, positionally aligned with the
     * input. An entry is null when its id could not be determined (a per-chunk noam failure, or
     * a response noam sent that could not be aligned back to the request). Never throws — a
     * caller that cannot register a word must still serve the user's quiz or chat.
     */
    public List<String> createLexemes(LanguageProfile profile, List<LexemeDraft> drafts) {
        if (drafts.isEmpty()) return List.of();

        var results = new ArrayList<String>(drafts.size());
        for (int start = 0; start < drafts.size(); start += LEXEME_CHUNK) {
            var chunk = drafts.subList(start, Math.min(start + LEXEME_CHUNK, drafts.size()));
            results.addAll(createLexemeChunk(profile, chunk));
        }
        return results;
    }

    private List<String> createLexemeChunk(LanguageProfile profile, List<LexemeDraft> chunk) {
        var items = chunk.stream().map(draft -> toLexemeItem(draft, profile)).toList();
        try {
            var responseBody = postForBody("/lexemes", new CreateLexemesBody(items));
            var response = mapper.readValue(responseBody, CreateLexemesResponse.class);
            return alignLexemeIds(chunk, response);
        } catch (NoamUnavailableException | JsonProcessingException e) {
            log.warn("Failed to register {} word(s) with noam: {}", chunk.size(), e.toString());
            return nullsFor(chunk.size());
        }
    }

    /**
     * {@code refLanguage} is always the profile's, also for a draft with no translation, so the gloss
     * noam auto-fills is in the student's reference language rather than noam's default.
     */
    private static LexemeItem toLexemeItem(LexemeDraft draft, LanguageProfile profile) {
        var translation = draft.translation() == null || draft.translation().isBlank() ? null : draft.translation();
        return new LexemeItem(draft.surface(), profile.studyLang(), translation, profile.refLang(), "NEUTRAL",
                profile.region());
    }

    /**
     * {@code lexemes[]} holds the successes in request order; every other request item appears
     * in {@code failed[]}, keyed by its original surface. Mis-pairing here would report one
     * word's SRS grade to a different lexeme, so a response that cannot be trusted to line up
     * (the sanity guard) is discarded wholesale rather than partially matched.
     */
    private static List<String> alignLexemeIds(List<LexemeDraft> chunk, CreateLexemesResponse response) {
        var lexemes = response.lexemes() == null ? List.<CreatedLexeme>of() : response.lexemes();
        var failed = response.failed() == null ? List.<FailedLexeme>of() : response.failed();
        if (lexemes.size() + failed.size() != chunk.size()) return nullsFor(chunk.size());

        var failedSurfaces = failed.stream().map(FailedLexeme::surface)
                .collect(Collectors.toCollection(ArrayList::new));
        var results = new ArrayList<String>(chunk.size());
        var lexemeIterator = lexemes.iterator();
        for (var draft : chunk) {
            if (failedSurfaces.remove(draft.surface())) {
                results.add(null);
            } else if (lexemeIterator.hasNext()) {
                results.add(lexemeIterator.next().lexemeId());
            } else {
                return nullsFor(chunk.size());
            }
        }
        return results;
    }

    private static List<String> nullsFor(int size) {
        return new ArrayList<>(Collections.nCopies(size, null));
    }

    /**
     * PUT to the caller's own resource: {@code /me<suffix>} with a Bearer, else
     * {@code /users/{id}<suffix>} with the yml user id of {@code profile}'s language.
     */
    private void put(NoamCaller caller, LanguageProfile profile, String suffix, Object body) {
        send(request(caller, profile, suffix).PUT(HttpRequest.BodyPublishers.ofString(writeJson(body))));
    }

    private void post(NoamCaller caller, LanguageProfile profile, String suffix, Object body) {
        send(request(caller, profile, suffix).POST(HttpRequest.BodyPublishers.ofString(writeJson(body))));
    }

    private String postForBody(String path, Object body) {
        return sendForBody(request(path).POST(HttpRequest.BodyPublishers.ofString(writeJson(body))));
    }

    private HttpRequest.Builder request(NoamCaller caller, LanguageProfile profile, String suffix) {
        return switch (caller) {
            case NoamCaller.Token token ->
                    request("/me" + suffix).header("Authorization", "Bearer " + token.accessToken());
            case NoamCaller.Legacy legacy -> request("/users/" + config.userIdFor(profile.studyLang()) + suffix);
        };
    }

    /** Anonymous request — no {@code Authorization} header (noam rejects an invalid one on any route). */
    private HttpRequest.Builder request(String path) {
        try {
            return HttpRequest.newBuilder(URI.create(config.baseUrl() + path))
                    .timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "application/json");
        } catch (IllegalArgumentException e) {
            throw new NoamUnavailableException("noam base URL is not configured", e);
        }
    }

    private String writeJson(Object body) {
        try {
            return mapper.writeValueAsString(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Failed to build noam request body", e);
        }
    }

    /** Releases the underlying {@link HttpClient}'s resources. */
    @Override
    public void close() {
        client.close();
    }

    private void send(HttpRequest.Builder requestBuilder) {
        sendForBody(requestBuilder);
    }

    private String sendForBody(HttpRequest.Builder requestBuilder) {
        try {
            var response = client.send(requestBuilder.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() / 100 == 2) return response.body();
            if (response.statusCode() == 401) throw new NoamUnauthorizedException("noam rejected the session");
            throw new NoamUnavailableException("noam returned HTTP " + response.statusCode());
        } catch (IOException e) {
            throw new NoamUnavailableException("noam request failed", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new NoamUnavailableException("noam request interrupted", e);
        }
    }
}
