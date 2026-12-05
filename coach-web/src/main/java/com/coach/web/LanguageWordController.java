package com.coach.web;

import com.coach.anthropic.ApiMessage;
import com.coach.anthropic.ClaudeClient;
import com.coach.anthropic.TextBlock;
import com.coach.coach.CoachService;
import com.coach.coach.InvalidRequestException;
import com.coach.coach.Text;
import com.coach.language.LanguageCoach;
import com.coach.language.LanguageCoaches;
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
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Ephemeral 字 vocabulary quiz of one language ({@code /api/spanish/words/*}): translate a word
 * list → masked hints, then check user answers server-side. Nothing is persisted — no JSONL, no
 * sidecar. An unknown {@code {language}} key is a 404.
 */
@RestController
@RequestMapping("/api/{language}/words")
public class LanguageWordController {

    private static final Logger log = LoggerFactory.getLogger(LanguageWordController.class);

    private final ClaudeClient claudeClient;
    private final CoachService coachService;
    private final WordSetStore wordSetStore;
    private final ModelsConfig models;
    private final NoamGateway noamGateway;
    private final LanguageCoaches languageCoaches;

    public LanguageWordController(ClaudeClient claudeClient, CoachService coachService,
                                  WordSetStore wordSetStore, ModelsConfig models, NoamGateway noamGateway,
                                  LanguageCoaches languageCoaches) {
        this.claudeClient = claudeClient;
        this.coachService = coachService;
        this.wordSetStore = wordSetStore;
        this.models = models;
        this.noamGateway = noamGateway;
        this.languageCoaches = languageCoaches;
    }

    private LanguageCoach coachOf(String language) {
        return languageCoaches.forKey(language)
                .orElseThrow(() -> new ConversationNotFoundException("Unknown language: " + language));
    }

    /**
     * Translate a comma/newline-separated list of study-language words to the reference language,
     * store the pairs ephemerally, and return masked hints so the user can recall the originals.
     */
    @PostMapping("/translate")
    public WordTranslateResponse translate(@PathVariable String language, @RequestBody WordTranslateRequest request,
                                           NoamCaller caller) {
        var coach = coachOf(language);
        List<String> tokens = coachService.parseWordList(request.words());
        if (tokens.isEmpty())
            throw new InvalidRequestException("word list must not be empty");

        ModelKey model = request.model() != null ? request.model() : models.defaultModel();
        String userText = String.join("\n", tokens);
        ApiMessage msg = new ApiMessage("user", List.of(new TextBlock(userText)));
        String answer = claudeClient.generate(model, List.of(msg), request.effort(),
                coach.profile().prompts().wordTranslate());

        List<WordPair> pairs = withLexemeIds(caller, coach, coachService.pairTranslations(tokens, answer));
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
    private List<WordPair> withLexemeIds(NoamCaller caller, LanguageCoach coach, List<WordPair> pairs) {
        var profile = coach.profile();
        if (noamGateway.isAvailable(caller, profile) == false) return pairs;

        List<LexemeDraft> drafts = pairs.stream()
                .map(p -> new LexemeDraft(p.target(), p.prompt()))
                .toList();
        List<String> ids = noamGateway.createLexemes(profile, drafts);

        List<WordPair> withIds = new ArrayList<>(pairs.size());
        for (int i = 0; i < pairs.size(); i++) {
            WordPair pair = pairs.get(i);
            withIds.add(new WordPair(pair.prompt(), pair.target(), pair.variants(), ids.get(i)));
        }
        return withIds;
    }

    /**
     * Mint a set from client-supplied {@code {lexemeId, term, gloss}} triples — no
     * LLM call, since the translations already exist upstream (e.g. noam). Returns the
     * same shape as {@link #translate}, so a seeded set is indistinguishable downstream.
     */
    @PostMapping("/seed")
    public WordTranslateResponse seed(@PathVariable String language, @RequestBody WordSeedRequest request) {
        coachOf(language);
        List<SeedItem> requested = request.items() == null ? List.of() : request.items();
        if (requested.isEmpty())
            throw new InvalidRequestException("word list must not be empty");
        for (SeedItem item : requested)
            if (item == null || isBlank(item.term()) || isBlank(item.gloss()))
                throw new InvalidRequestException("term and gloss must not be blank");

        List<WordPair> pairs = new ArrayList<>();
        for (SeedItem item : requested)
            pairs.add(new WordPair(item.gloss(), Text.stripEdges(item.term()), List.of(), item.lexemeId()));
        Collections.shuffle(pairs);

        return respond(pairs);
    }

    /**
     * Grade user answers for a previously translated set (single-use).
     * Matching is case- and accent-insensitive. No LLM call is made.
     */
    @PostMapping("/check")
    public WordCheckResponse check(@PathVariable String language, @RequestBody WordCheckRequest request,
                                   NoamCaller caller) {
        var coach = coachOf(language);
        List<WordPair> pairs = wordSetStore.take(request.setId())
                .orElseThrow(() -> new ConversationNotFoundException("Word set expired — start again."));

        List<String> answers = request.answers() != null ? request.answers() : List.of();
        List<Boolean> hintsUsed = request.hintsUsed() != null ? request.hintsUsed() : List.of();
        List<WordResult> results = new ArrayList<>();
        for (int i = 0; i < pairs.size(); i++) {
            WordPair pair = pairs.get(i);
            String answer = i < answers.size() ? answers.get(i) : "";
            boolean correct = coach.matches(answer, pair);
            boolean fullHint = i < hintsUsed.size() && Boolean.TRUE.equals(hintsUsed.get(i));
            results.add(new WordResult(pair.prompt(), pair.target(), correct, fullHint));
        }
        reportReviews(caller, coach, pairs, results);
        return new WordCheckResponse(results);
    }

    /**
     * Post one noam review per pair with a lexeme id. A noam outage must not fail the quiz,
     * and it is swallowed per word: the set is single-use, so one failed post must not cost
     * the grades of every word after it.
     */
    private void reportReviews(NoamCaller caller, LanguageCoach coach, List<WordPair> pairs,
                               List<WordResult> results) {
        for (int i = 0; i < pairs.size(); i++) {
            String lexemeId = pairs.get(i).lexemeId();
            if (isBlank(lexemeId)) continue;
            WordResult result = results.get(i);
            try {
                noamGateway.recordReview(caller, coach.profile(), lexemeId, grade(result.correct(), result.fullHint()));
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
                .map(p -> new WordPrompt(p.prompt(), coachService.maskHint(p.target()), p.target()))
                .toList();
        return new WordTranslateResponse(setId, items);
    }
}
