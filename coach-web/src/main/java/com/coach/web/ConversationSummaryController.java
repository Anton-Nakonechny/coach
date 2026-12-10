package com.coach.web;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import com.auth.client.AuthenticatedUser;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.coach.anthropic.ApiMessage;
import com.coach.anthropic.ClaudeClient;
import com.coach.anthropic.TextBlock;
import com.coach.coach.CoachMeta;
import com.coach.coach.ConversationSummaryParser;
import com.coach.coach.InvalidRequestException;
import com.coach.coach.TranscriptMessage;
import com.coach.language.LanguageCoach;
import com.coach.language.LanguageCoaches;
import com.coach.model.ModelsConfig;
import com.coach.store.ConversationFolder;
import com.coach.store.ConversationScope;
import com.coach.store.ConversationStore;
import com.coach.web.dto.ConversationSummary;
import com.coach.web.dto.SummaryRequest;

/**
 * The 谈 conversation summary: one extra LLM call over the stored transcript, saved in the
 * {@code <id>.summary.jsonl} sidecar. Creating it closes the chat ({@link ConversationClosedException}
 * on later turns). Never part of the history resent to the tutor.
 */
@RestController
@RequestMapping("/api/conversations/{conversationId}/summary")
public class ConversationSummaryController {

    private final ClaudeClient claudeClient;
    private final ConversationStore store;
    private final ModelsConfig models;
    private final LanguageCoaches languageCoaches;

    public ConversationSummaryController(ClaudeClient claudeClient, ConversationStore store,
                                         ModelsConfig models, LanguageCoaches languageCoaches) {
        this.claudeClient = claudeClient;
        this.store = store;
        this.models = models;
        this.languageCoaches = languageCoaches;
    }

    @PostMapping
    public ConversationSummary create(@PathVariable String conversationId,
                                      @RequestBody(required = false) SummaryRequest request,
                                      Optional<AuthenticatedUser> user) {
        var folder = folderOf(user);
        var existing = folder.summary(conversationId);
        if (existing.isPresent()) return existing.get();
        // Any language's 谈 chat can be summarized, in that language.
        var conversationCoach = folder.coachMeta(conversationId)
                .map(CoachMeta::coachType)
                .flatMap(t -> languageCoaches.forType(t).filter(c -> c.profile().conversationType() == t));
        var messages = folder.loadMessages(conversationId).stream()
                .map(m -> new TranscriptMessage(m.role().value(), m.content()))
                .toList();
        if (messages.isEmpty()) throw new ConversationNotFoundException("Conversation not found");
        if (conversationCoach.isPresent())
            return summarize(conversationCoach.get(), folder, conversationId, messages, request);
        throw new InvalidRequestException("Only a language conversation can be summarized");
    }

    private ConversationSummary summarize(LanguageCoach coach, ConversationFolder folder, String conversationId,
                                          List<TranscriptMessage> messages, SummaryRequest request) {
        var model = request == null || request.model() == null ? models.defaultModel() : request.model();
        var effort = request == null ? null : request.effort();
        var forgiving = Optional.ofNullable(request).map(SummaryRequest::forgiving).orElse(false);
        var prompts = coach.profile().prompts();
        var system = forgiving
                ? prompts.conversationSummary() + "\n\n" + prompts.conversationSummaryForgiving()
                : prompts.conversationSummary();
        var transcript = coach.conversationTranscript(messages);
        var answer = claudeClient.generate(model,
                List.of(new ApiMessage("user", List.of(new TextBlock(transcript)))), effort, system);
        var items = ConversationSummaryParser.parse(answer, coach.profile().markers());
        // Saving it would close the chat for good with nothing to show; the client retries instead.
        if (items.isEmpty()) throw new IllegalStateException("The summary came back empty");
        var summary = new ConversationSummary(items, model.value(), effort, Instant.now().toString());
        folder.saveSummary(conversationId, summary);
        return summary;
    }

    @GetMapping
    public ConversationSummary get(@PathVariable String conversationId, Optional<AuthenticatedUser> user) {
        return folderOf(user).summary(conversationId)
                .orElseThrow(() -> new ConversationNotFoundException("No summary"));
    }

    private ConversationFolder folderOf(Optional<AuthenticatedUser> user) {
        user.ifPresent(u -> store.recordUser(u.id(), u.email()));
        return store.in(user.<ConversationScope>map(u -> new ConversationScope.User(u.id()))
                .orElse(ConversationScope.LEGACY));
    }
}
