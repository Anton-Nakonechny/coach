package com.coach.web;

import com.auth.client.AuthenticatedUser;
import com.coach.anthropic.AttachmentBlock;
import com.coach.anthropic.ClaudeClient;
import com.coach.attach.AttachmentService;
import com.coach.coach.CoachMeta;
import com.coach.coach.CoachService;
import com.coach.coach.ConversationReplyParser;
import com.coach.coach.InvalidRequestException;
import com.coach.coach.QuestionParser;
import com.coach.coach.VerdictParser;
import com.coach.language.LanguageCoach;
import com.coach.language.LanguageCoaches;
import com.coach.model.CoachType;
import com.coach.model.ModelKey;
import com.coach.model.ModelsConfig;
import com.coach.noam.NoamCaller;
import com.coach.noam.NoamGateway;
import com.coach.noam.ProfileStatus;
import com.coach.noam.LanguageReviewReporter;
import com.coach.store.ConversationFolder;
import com.coach.store.ConversationScope;
import com.coach.store.ConversationStore;
import com.coach.web.dto.ChatRequest;
import com.coach.web.dto.ChatResponse;
import com.coach.web.dto.ConversationItem;
import com.coach.web.dto.MessageItem;
import com.coach.dto.QuizQuestion;
import com.coach.dto.TopicSection;
import jakarta.validation.Valid;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestPart;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * HTTP routes — Java port of the FastAPI routes in {@code app.py}.
 *
 * <p>Request flow for {@code /api/chat}: persist the user turn, call Claude,
 * persist the assistant turn, return the answer. The Anthropic API is stateless,
 * so every turn resends the full history rebuilt from disk.
 *
 * <p>Every conversation route works inside one {@link ConversationScope}: a signed-in
 * caller ({@code Optional<AuthenticatedUser>} present, resolved by auth-client's Bearer
 * filter) gets their own {@code users/<uuid>/} folder, an anonymous one the legacy root.
 * In a user scope an unknown conversation id is a 404 even on {@code /api/chat}; the
 * legacy scope keeps its old leniency (an unknown id just starts that file).
 */
@RestController
@RequestMapping("/api")
public class ChatController {

    private static final Logger log = LoggerFactory.getLogger(ChatController.class);

    private final ClaudeClient claudeClient;
    private final ConversationStore store;
    private final ModelsConfig models;
    private final AttachmentService attachments;
    private final CoachService coachService;
    private final TurnReplayGuard replayGuard;
    private final NoamGateway noamGateway;
    private final LanguageReviewReporter reviewReporter;
    private final LanguageCoaches languageCoaches;

    public ChatController(ClaudeClient claudeClient, ConversationStore store, ModelsConfig models,
                          AttachmentService attachments, CoachService coachService,
                          TurnReplayGuard replayGuard, NoamGateway noamGateway,
                          LanguageReviewReporter reviewReporter, LanguageCoaches languageCoaches) {
        this.claudeClient = claudeClient;
        this.store = store;
        this.models = models;
        this.attachments = attachments;
        this.coachService = coachService;
        this.replayGuard = replayGuard;
        this.noamGateway = noamGateway;
        this.reviewReporter = reviewReporter;
        this.languageCoaches = languageCoaches;
    }

    /** Text-only chat turn (JSON body) — the original contract, unchanged. */
    @PostMapping(value = "/chat", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ChatResponse chat(@Valid @RequestBody ChatRequest request, Optional<AuthenticatedUser> user,
                         NoamCaller caller) {
        var scope = scopeOf(user);
        return replayGuard.once(scope.key(), request.clientTurnId(), request.conversationId(),
                () -> handle(request, List.of(), scope, caller));
    }

    /** Chat turn with file attachments (multipart): a JSON {@code request} part + {@code files}. */
    @PostMapping(value = "/chat", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ChatResponse chatMultipart(@Valid @RequestPart("request") ChatRequest request,
                                      @RequestPart(value = "files", required = false) MultipartFile[] files,
                                      Optional<AuthenticatedUser> user, NoamCaller caller) {
        List<MultipartFile> parts = files == null ? List.of() : List.of(files);
        var scope = scopeOf(user);
        return replayGuard.once(scope.key(), request.clientTurnId(), request.conversationId(),
                () -> handle(request, parts, scope, caller));
    }

    /** The caller's scope; a signed-in caller's {@code user.json} snapshot is kept current on the way. */
    private ConversationScope scopeOf(Optional<AuthenticatedUser> user) {
        user.ifPresent(u -> store.recordUser(u.id(), u.email()));
        return user.<ConversationScope>map(u -> new ConversationScope.User(u.id()))
                .orElse(ConversationScope.LEGACY);
    }

    private ConversationFolder folderOf(Optional<AuthenticatedUser> user) {
        return store.in(scopeOf(user));
    }

    private ChatResponse handle(ChatRequest request, List<MultipartFile> files, ConversationScope scope,
                                NoamCaller caller) {
        var folder = store.in(scope);
        CoachType coach = request.coachType() != null ? request.coachType() : CoachType.NONE;
        String message = request.message();
        // The language coach being started, if any: its 語 (coachType) or 谈 (conversationType).
        var startedLanguage = languageCoaches.forType(coach);
        boolean startsLanguageChat = startedLanguage.map(l -> l.profile().coachType() == coach).orElse(false);
        boolean startsConversation = startedLanguage.map(l -> l.profile().conversationType() == coach).orElse(false);

        if (StringUtils.hasText(request.topic())
                && startsLanguageChat == false && coach != CoachType.CLAUDE_ARCHITECT
                && coach != CoachType.JAVA && coach != CoachType.SYSTEM_DESIGN)
            throw new InvalidRequestException(
                    "topic can only be set for a language tutor, the Claude Architect coach, "
                            + "the Java coach, or the System Design coach");
        if (coach != CoachType.NONE && StringUtils.hasText(request.conversationId()))
            throw new InvalidRequestException("coachType can only be set when starting a new chat");

        if (startsLanguageChat) {
            if (StringUtils.hasText(message) == false && files.isEmpty())
                throw new InvalidRequestException(
                        "message or files are required for the " + startedLanguage.get().profile().label() + " tutor");
        } else if (coach == CoachType.CLAUDE_ARCHITECT) {
            if (!StringUtils.hasText(request.topic()))
                throw new InvalidRequestException("topic is required for the Claude Architect coach");
            if (StringUtils.hasText(message))
                throw new InvalidRequestException("message must be blank when starting a coach chat");
            if (!files.isEmpty())
                throw new InvalidRequestException("files are not allowed when starting a Claude Architect chat");
        } else if (coach == CoachType.JAVA || coach == CoachType.SYSTEM_DESIGN) {
            if (!StringUtils.hasText(request.topic()))
                throw new InvalidRequestException("topic is required for the " + coach.shortLabel() + " coach");
            if (StringUtils.hasText(message))
                throw new InvalidRequestException("message must be blank when starting a coach chat");
            if (!files.isEmpty())
                throw new InvalidRequestException(
                        "files are not allowed when starting a " + coach.shortLabel() + " coach chat");
        } else if (startsConversation) {
            if (StringUtils.hasText(message))
                throw new InvalidRequestException("message must be blank when starting a coach chat");
            if (files.isEmpty() == false)
                throw new InvalidRequestException("files are not allowed when starting a "
                        + startedLanguage.get().profile().label() + " conversation");
        } else if (coach != CoachType.NONE) {
            if (StringUtils.hasText(message))
                throw new InvalidRequestException("message must be blank when starting a coach chat");
            message = CoachService.OPENING_INSTRUCTION;
        } else if (!StringUtils.hasText(message) && files.isEmpty()) {
            throw new InvalidRequestException("message must not be blank");
        }
        // A signed-in caller can't start a language chat noam confirms they have no profile for;
        // UNKNOWN (noam down) and anonymous callers are let through.
        if (startedLanguage.isPresent() && caller instanceof NoamCaller.Token
                && noamGateway.profileStatus(caller, startedLanguage.get().profile()) == ProfileStatus.ABSENT)
            throw new NoProfileException("No " + startedLanguage.get().profile().label() + " study profile in noam");
        // A signed-in user may only continue a conversation of their own folder.
        if (scope instanceof ConversationScope.User && StringUtils.hasText(request.conversationId())
                && !folder.exists(request.conversationId()))
            throw new ConversationNotFoundException("Conversation not found");
        // A summarized 谈 chat is closed: reject before anything is appended.
        if (StringUtils.hasText(request.conversationId()) && folder.hasSummary(request.conversationId()))
            throw new ConversationClosedException("Conversation is closed");

        ModelKey model = request.model() != null ? request.model() : models.defaultModel();
        String effort = request.effort();

        String conversationId = StringUtils.hasText(request.conversationId())
                ? request.conversationId()
                : UUID.randomUUID().toString().replace("-", "");

        CoachMeta newMeta = null;
        if (startsLanguageChat) {
            var language = startedLanguage.get();
            // Validates topic membership when a topic is given; skips validation for topic-less start.
            newMeta = language.start(StringUtils.hasText(request.topic()) ? request.topic().trim() : null,
                    languageCoaches.coachesDir());
            message = language.openingPrompt(newMeta.topic(), StringUtils.hasText(message) ? message.trim() : null);
        } else if (coach == CoachType.CLAUDE_ARCHITECT) {
            newMeta = coachService.startClaudeArchitect(request.topic().trim());
            message = coachService.claudeOpeningInstruction(newMeta);
        } else if (coach == CoachType.JAVA) {
            newMeta = coachService.startJava(request.topic().trim());
            message = coachService.javaOpeningInstruction(newMeta);
        } else if (coach == CoachType.SYSTEM_DESIGN) {
            newMeta = coachService.startSystemDesign(request.topic().trim());
            message = coachService.systemDesignOpeningInstruction(newMeta);
        } else if (startsConversation) {
            var language = startedLanguage.get();
            newMeta = language.startConversation();
            message = language.profile().prompts().conversationOpening();
        } else if (coach != CoachType.NONE) {
            newMeta = coachService.startCoach(coach);
        }

        // Process attachments before writing the sidecar so a rejected file leaves no orphan.
        List<AttachmentBlock> uploaded = attachments.process(files);
        if (newMeta != null)
            folder.saveCoachMeta(conversationId, newMeta);
        // Reuse the just-built meta on a coach-start turn; continuing turns read it from disk.
        var meta = newMeta == null ? folder.coachMeta(conversationId) : Optional.of(newMeta);
        // The chat's language coach (語 or 谈), from the meta so a continuing turn finds it too.
        var language = meta.flatMap(m -> languageCoaches.forType(m.coachType()));
        var profile = language.map(LanguageCoach::profile).orElse(null);
        // A profile is only ever found through a present meta.
        boolean languageChat = profile != null && meta.get().coachType() == profile.coachType();
        boolean conversationChat = profile != null && meta.get().coachType() == profile.conversationType();
        boolean verdicts = languageChat && noamGateway.isAvailable(caller, profile);
        if (languageChat && verdicts == false) log.info("noam unavailable; 語 verdicts off for this turn");
        boolean forgiving = Boolean.TRUE.equals(request.forgiving());
        String system = meta.map(m -> language.isPresent()
                ? language.get().systemPrompt(m, verdicts, forgiving)
                : coachService.systemPrompt(m)).orElse(null);

        folder.appendMessage(conversationId, "user", message, model.value(), effort, uploaded);
        String answer;
        try {
            answer = claudeClient.generate(model, folder.apiMessages(conversationId), effort, system);
        } catch (RuntimeException e) {
            folder.rollbackLastUserTurn(conversationId);
            throw e;
        }
        VerdictParser.Verdicts parsed = verdicts ? VerdictParser.parse(answer, profile.markers()) : null;
        String finalAnswer = parsed == null ? answer : parsed.strippedAnswer();
        folder.appendMessage(conversationId, "assistant", finalAnswer, model.value(), effort);
        if (parsed != null) reviewReporter.report(caller, profile, parsed.items());

        var sentences = languageChat ? ConversationHistory.parseSentences(finalAnswer) : null;
        var question = meta
                .filter(m -> m.coachType() == CoachType.CLAUDE_ARCHITECT)
                .map(__ -> QuestionParser.parse(finalAnswer))
                .orElse(null);
        if (conversationChat == false)
            return new ChatResponse(finalAnswer, model, conversationId, sentences, question, null);
        // 谈: the raw reply (both blocks) stays persisted; the client gets only the spoken text.
        var reply = ConversationReplyParser.parse(finalAnswer, profile.markers());
        captureConversationTopic(folder, conversationId, meta.get(), reply.topic());
        return new ChatResponse(reply.spokenText(), model, conversationId, sentences, question, reply.corrections());
    }

    /**
     * Saves a 谈 chat's topic into its meta once it has enough user replies — only while no
     * topic is set yet, so a captured caption never shifts; a reply without one retries next turn.
     */
    private void captureConversationTopic(ConversationFolder folder, String conversationId, CoachMeta meta,
                                          String topic) {
        if (meta.topic() != null || topic == null) return;
        if (ConversationHistory.userReplies(folder, conversationId) < LanguageCoach.CONVERSATION_TOPIC_AFTER_ROUNDS)
            return;
        folder.saveCoachMeta(conversationId, new CoachMeta(meta.coachType(), meta.promptFile(), topic));
    }

    /** A language coach's topic sections, e.g. {@code /coaches/spanish/topics}; the other coaches have literal routes. */
    @GetMapping("/coaches/{key}/topics")
    public List<TopicSection> languageTopics(@PathVariable String key) {
        var language = languageCoaches.forKey(key)
                .orElseThrow(() -> new ConversationNotFoundException("Unknown coach: " + key));
        return language.topics(languageCoaches.coachesDir());
    }

    @GetMapping("/coaches/claude-architect/topics")
    public List<String> claudeTopics() {
        return coachService.claudeTopics();
    }

    @GetMapping("/coaches/java/topics")
    public List<String> javaTopics() {
        return coachService.javaTopics();
    }

    @GetMapping("/coaches/system-design/topics")
    public List<String> systemDesignTopics() {
        return coachService.systemDesignTopics();
    }

    @GetMapping("/models")
    public Map<String, Object> models() {
        return Map.of(
                "models", models.models(),
                "effortLevels", models.effortLevels(),
                "defaultModel", models.defaultModel(),
                "defaultEffort", models.defaultEffort());
    }

    @GetMapping("/conversations")
    public List<ConversationItem> listConversations(Optional<AuthenticatedUser> user) {
        return folderOf(user).listConversations();
    }

    @GetMapping("/conversations/{conversationId}")
    public List<MessageItem> getConversation(@PathVariable String conversationId, Optional<AuthenticatedUser> user) {
        return ConversationHistory.load(folderOf(user), conversationId);
    }

    @DeleteMapping("/conversations")
    public Map<String, Object> deleteAllConversations(Optional<AuthenticatedUser> user) {
        int count = folderOf(user).archiveAllConversations();
        return Map.of("status", "archived", "count", count);
    }

    @DeleteMapping("/conversations/{conversationId}")
    public Map<String, Object> deleteConversation(@PathVariable String conversationId, Optional<AuthenticatedUser> user) {
        if (!folderOf(user).archiveConversation(conversationId))
            throw new ConversationNotFoundException("Conversation not found");
        return Map.of("status", "archived", "conversationId", conversationId);
    }
}
