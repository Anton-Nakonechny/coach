package com.coach.store;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import com.coach.anthropic.ApiMessage;
import com.coach.anthropic.AttachmentBlock;
import com.coach.anthropic.SdkFileUploadGateway;
import com.coach.coach.CoachMeta;
import com.coach.config.AppConfig;
import com.coach.web.dto.AdminConversationItem;
import com.coach.web.dto.AdminUserItem;
import com.coach.web.dto.ConversationItem;
import com.coach.web.dto.MessageItem;

import static java.nio.charset.StandardCharsets.UTF_8;

/**
 * JSON-Lines per-conversation persistence — Java port of {@code conversation_store.py}.
 *
 * <p>Ownership is decided by folder, not by a field in the file:
 * <pre>
 * conversations/
 *   &lt;id&gt;.jsonl, &lt;id&gt;.meta.json, archive/   ← legacy scope (anonymous requests)
 *   users/&lt;uuid&gt;/
 *     user.json                               ← {"userId","email","lastSeenAt"}, display only
 *     &lt;id&gt;.jsonl, &lt;id&gt;.meta.json, archive/   ← same formats, owned by that auth user
 * </pre>
 * {@link #in(ConversationScope)} hands out the {@link ConversationFolder} a request works in;
 * the per-conversation methods here are wrappers over the legacy folder. The cross-user
 * views ({@link #listAll()}, {@link #listUsers()}) back the admin routes only.
 */
@Component
public class ConversationStore {

    /** How stale {@code user.json}'s {@code lastSeenAt} may get before a request refreshes it. */
    private static final Duration LAST_SEEN_REFRESH = Duration.ofHours(1);

    private final ObjectMapper mapper;
    private final Path convDir;
    private final SdkFileUploadGateway fileGateway;

    public ConversationStore(AppConfig config, SdkFileUploadGateway fileGateway, ObjectMapper mapper) {
        this.convDir = Path.of(config.conversationsDir());
        this.fileGateway = fileGateway;
        this.mapper = mapper;
    }

    /** The folder holding {@code scope}'s conversations. */
    public ConversationFolder in(ConversationScope scope) {
        return new ConversationFolder(dirOf(scope), mapper, fileGateway);
    }

    private Path dirOf(ConversationScope scope) {
        return switch (scope) {
            case ConversationScope.Legacy legacy -> convDir;
            case ConversationScope.User user -> userDir(user.id());
        };
    }

    private Path usersDir() {
        return convDir.resolve("users");
    }

    private Path userDir(UUID id) {
        return usersDir().resolve(id.toString());
    }

    private Path userJson(UUID id) {
        return userDir(id).resolve("user.json");
    }

    // ----------------------------------------------------------------------- //
    // Legacy-folder wrappers (anonymous requests, existing callers)
    // ----------------------------------------------------------------------- //

    private ConversationFolder legacy() {
        return in(ConversationScope.LEGACY);
    }

    public void appendMessage(String conversationId, String role, String content,
                              String model, String effort) {
        legacy().appendMessage(conversationId, role, content, model, effort);
    }

    public void appendMessage(String conversationId, String role, String content,
                              String model, String effort, List<AttachmentBlock> attachments) {
        legacy().appendMessage(conversationId, role, content, model, effort, attachments);
    }

    public void saveCoachMeta(String conversationId, CoachMeta meta) {
        legacy().saveCoachMeta(conversationId, meta);
    }

    public Optional<CoachMeta> coachMeta(String conversationId) {
        return legacy().coachMeta(conversationId);
    }

    public List<MessageItem> loadMessages(String conversationId) {
        return legacy().loadMessages(conversationId);
    }

    public void rollbackLastUserTurn(String conversationId) {
        legacy().rollbackLastUserTurn(conversationId);
    }

    public List<ApiMessage> apiMessages(String conversationId) {
        return legacy().apiMessages(conversationId);
    }

    public List<ConversationItem> listConversations() {
        return legacy().listConversations();
    }

    public boolean archiveConversation(String conversationId) {
        return legacy().archiveConversation(conversationId);
    }

    public int archiveAllConversations() {
        return legacy().archiveAllConversations();
    }

    // ----------------------------------------------------------------------- //
    // Users (users/<uuid>/user.json) and the cross-user admin views
    // ----------------------------------------------------------------------- //

    private record UserSnapshot(String email, Instant lastSeenAt) { }

    /**
     * Keep {@code users/<id>/user.json} current for display: written when missing, when the
     * email changed, or when {@code lastSeenAt} is over an hour old — never on every request.
     */
    public void recordUser(UUID id, String email) {
        var snapshot = readUser(id);
        var now = Instant.now();
        boolean fresh = snapshot.filter(s -> s.email().equals(email)
                && s.lastSeenAt() != null && s.lastSeenAt().plus(LAST_SEEN_REFRESH).isAfter(now)).isPresent();
        if (fresh) return;
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("userId", id.toString());
        record.put("email", email);
        record.put("lastSeenAt", now.toString());
        try {
            Files.createDirectories(userDir(id));
            Files.writeString(userJson(id), mapper.writeValueAsString(record), UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private Optional<UserSnapshot> readUser(UUID id) {
        var file = userJson(id);
        if (!Files.exists(file)) return Optional.empty();
        try {
            JsonNode node = mapper.readTree(Files.readString(file, UTF_8));
            var email = ConversationFolder.text(node, "email");
            var lastSeen = ConversationFolder.text(node, "lastSeenAt");
            if (email == null) return Optional.empty();
            return Optional.of(new UserSnapshot(email, lastSeen == null ? null : Instant.parse(lastSeen)));
        } catch (IOException | DateTimeParseException e) {
            return Optional.empty();
        }
    }

    /** Whether any request of this user has ever reached the store (its folder exists). */
    public boolean hasUser(UUID id) {
        return Files.isDirectory(userDir(id));
    }

    /** Every user folder under {@code users/}; entries that aren't a UUID are ignored. */
    public List<ConversationScope.User> userScopes() {
        if (!Files.isDirectory(usersDir())) return List.of();
        try (Stream<Path> stream = Files.list(usersDir())) {
            return stream.filter(Files::isDirectory)
                    .map(p -> parseUuid(p.getFileName().toString()))
                    .flatMap(Optional::stream)
                    .sorted()
                    .map(ConversationScope.User::new)
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Optional<UUID> parseUuid(String name) {
        try {
            var id = UUID.fromString(name);
            return id.toString().equals(name) ? Optional.of(id) : Optional.empty();
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /** Known users, by email, with how many live conversations each one has. */
    public List<AdminUserItem> listUsers() {
        return userScopes().stream()
                .map(scope -> {
                    var snapshot = readUser(scope.id());
                    return new AdminUserItem(scope.id(),
                            snapshot.map(UserSnapshot::email).orElse(null),
                            snapshot.map(UserSnapshot::lastSeenAt).orElse(null),
                            in(scope).listConversations().size());
                })
                .sorted(Comparator.comparing(AdminUserItem::email, Comparator.nullsLast(Comparator.naturalOrder())))
                .toList();
    }

    /** Every conversation, legacy and all users', newest-first. */
    public List<AdminConversationItem> listAll() {
        List<ConversationScope> scopes = new ArrayList<>();
        scopes.add(ConversationScope.LEGACY);
        scopes.addAll(userScopes());
        return listAll(scopes);
    }

    /** The conversations of just these scopes, merged newest-first. */
    public List<AdminConversationItem> listAll(List<? extends ConversationScope> scopes) {
        return scopes.stream()
                .flatMap(scope -> adminItems(scope).stream())
                .sorted(Comparator.comparing(AdminConversationItem::updatedAt).reversed())
                .toList();
    }

    private List<AdminConversationItem> adminItems(ConversationScope scope) {
        UUID ownerId = scope instanceof ConversationScope.User user ? user.id() : null;
        String ownerEmail = ownerId == null ? null : readUser(ownerId).map(UserSnapshot::email).orElse(null);
        return in(scope).listed().stream()
                .map(l -> new AdminConversationItem(ownerId, ownerEmail, l.item().conversationId(),
                        l.item().preview(), l.item().coachType(), l.item().summarized(), l.updatedAt()))
                .toList();
    }
}
