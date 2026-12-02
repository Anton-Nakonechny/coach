package com.coach.web;

import com.coach.anthropic.ApiMessage;
import com.coach.anthropic.ClaudeClient;
import com.coach.anthropic.TextBlock;
import com.coach.coach.CoachService;
import com.coach.coach.Text;
import com.coach.coach.InvalidRequestException;
import com.coach.model.ModelKey;
import com.coach.model.ModelsConfig;
import com.coach.noam.LexemeDraft;
import com.coach.noam.NoamCaller;
import com.coach.noam.NoamGateway;
import com.coach.noam.NoamUnavailableException;
import com.coach.web.dto.SeedItem;
import com.coach.web.dto.WordCheckRequest;
import com.coach.web.dto.WordCheckResponse;
import com.coach.web.dto.WordPrompt;
import com.coach.web.dto.WordResult;
import com.coach.web.dto.WordSeedRequest;
import com.coach.web.dto.WordTranslateRequest;
import com.coach.web.dto.WordTranslateResponse;
import com.coach.word.WordPair;
import com.coach.word.WordSetStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Ephemeral 字 vocabulary quiz: translate a word list → masked hints, then check
 * user answers server-side. Nothing is persisted — no JSONL, no sidecar.
 */
@RestController
@RequestMapping("/api/spanish/words")
public class SpanishWordController {

    private static final Logger log = LoggerFactory.getLogger(SpanishWordController.class);

    private final ClaudeClient claudeClient;
    private final CoachService coachService;
    private final WordSetStore wordSetStore;
    private final ModelsConfig models;
    private final NoamGateway noamGateway;

    public SpanishWordController(ClaudeClient claudeClient, CoachService coachService,
                                 WordSetStore wordSetStore, ModelsConfig models, NoamGateway noamGateway) {
        this.claudeClient = claudeClient;
        this.coachService = coachService;
        this.wordSetStore = wordSetStore;
        this.models = models;
        this.noamGateway = noamGateway;
    }

    /**
     * Translate a comma/newline-separated list of Spanish words to English, store the
     * pairs ephemerally, and return masked hints so the user can recall the Spanish.
     */
    @PostMapping("/translate")
    public WordTranslateResponse translate(@RequestBody WordTranslateRequest request, NoamCaller caller) {
        List<String> tokens = coachService.parseWordList(request.words());
        if (tokens.isEmpty())
            throw new InvalidRequestException("word list must not be empty");

        ModelKey model = request.model() != null ? request.model() : models.defaultModel();
        String userText = String.join("\n", tokens);
        ApiMessage msg = new ApiMessage("user", List.of(new TextBlock(userText)));
        String answer = claudeClient.generate(model, List.of(msg), request.effort(),
                CoachService.WORD_TRANSLATE_SYSTEM);

        List<WordPair> pairs = withLexemeIds(caller, coachService.pairTranslations(tokens, answer));
        List<WordPair> shuffled = new ArrayList<>(pairs);
        Collections.shuffle(shuffled);

        return respond(shuffled);
    }

    /**
     * Register a hand-typed set's words in noam so grading can report reviews, same as a
     * 文-seeded set. A no-op (not even an HTTP call) when noam is unavailable — requirement
     * #1 of T16: both 語 and 字 modes must keep working unchanged with no noam connection.
     * Runs before the shuffle so {@code pairs} and the draft list stay positionally aligned.
     */
    private List<WordPair> withLexemeIds(NoamCaller caller, List<WordPair> pairs) {
        if (!noamGateway.isAvailable(caller)) return pairs;

        List<LexemeDraft> drafts = pairs.stream()
                .map(p -> new LexemeDraft(p.spanishOriginal(), p.english()))
                .toList();
        List<String> ids = noamGateway.createLexemes(drafts);

        List<WordPair> withIds = new ArrayList<>(pairs.size());
        for (int i = 0; i < pairs.size(); i++) {
            WordPair pair = pairs.get(i);
            withIds.add(new WordPair(pair.english(), pair.spanishOriginal(), ids.get(i)));
        }
        return withIds;
    }

    /**
     * Mint a set from client-supplied {@code {lexemeId, spanish, english}} triples — no
     * LLM call, since the translations already exist upstream (e.g. noam). Returns the
     * same shape as {@link #translate}, so a seeded set is indistinguishable downstream.
     */
    @PostMapping("/seed")
    public WordTranslateResponse seed(@RequestBody WordSeedRequest request) {
        List<SeedItem> requested = request.items() == null ? List.of() : request.items();
        if (requested.isEmpty())
            throw new InvalidRequestException("word list must not be empty");
        for (SeedItem item : requested)
            if (item == null || isBlank(item.spanish()) || isBlank(item.english()))
                throw new InvalidRequestException("spanish and english must not be blank");

        List<WordPair> pairs = new ArrayList<>();
        for (SeedItem item : requested)
            pairs.add(new WordPair(item.english(), Text.stripEdges(item.spanish()), item.lexemeId()));
        Collections.shuffle(pairs);

        return respond(pairs);
    }

    /**
     * Grade user answers for a previously translated set (single-use).
     * Matching is case- and accent-insensitive. No LLM call is made.
     */
    @PostMapping("/check")
    public WordCheckResponse check(@RequestBody WordCheckRequest request, NoamCaller caller) {
        List<WordPair> pairs = wordSetStore.take(request.setId())
                .orElseThrow(() -> new ConversationNotFoundException("Word set expired — start again."));

        List<String> answers = request.answers() != null ? request.answers() : List.of();
        List<Boolean> hintsUsed = request.hintsUsed() != null ? request.hintsUsed() : List.of();
        List<WordResult> results = new ArrayList<>();
        for (int i = 0; i < pairs.size(); i++) {
            WordPair pair = pairs.get(i);
            String answer = i < answers.size() ? answers.get(i) : "";
            boolean correct = !answer.isBlank()
                    && Text.normalizeKey(answer).equals(Text.normalizeKey(pair.spanishOriginal()));
            boolean fullHint = i < hintsUsed.size() && Boolean.TRUE.equals(hintsUsed.get(i));
            results.add(new WordResult(pair.english(), pair.spanishOriginal(), correct, fullHint));
        }
        reportReviews(caller, pairs, results);
        return new WordCheckResponse(results);
    }

    /**
     * Post one noam review per pair with a lexeme id. A noam outage must not fail the quiz,
     * and it is swallowed per word: the set is single-use, so one failed post must not cost
     * the grades of every word after it.
     */
    private void reportReviews(NoamCaller caller, List<WordPair> pairs, List<WordResult> results) {
        for (int i = 0; i < pairs.size(); i++) {
            String lexemeId = pairs.get(i).lexemeId();
            if (isBlank(lexemeId)) continue;
            WordResult result = results.get(i);
            try {
                noamGateway.recordReview(caller, lexemeId, grade(result.correct(), result.fullHint()));
            } catch (NoamUnavailableException e) {
                log.warn("Failed to report word-quiz review for {} to noam: {}", lexemeId, e.toString());
            }
        }
    }

    static String grade(boolean correct, boolean fullHint) {
        if (correct && !fullHint) return "GOOD";
        if (correct) return "HARD";
        return "AGAIN";
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    /** Store {@code pairs} and build the shared translate/seed response from the same list. */
    private WordTranslateResponse respond(List<WordPair> pairs) {
        String setId = wordSetStore.put(pairs);
        List<WordPrompt> items = pairs.stream()
                .map(p -> new WordPrompt(p.english(), coachService.maskHint(p.spanishOriginal()),
                        p.spanishOriginal()))
                .toList();
        return new WordTranslateResponse(setId, items);
    }
}
