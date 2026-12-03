package com.coach.web;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.auth.client.AuthenticatedUser;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.coach.coach.InvalidRequestException;
import com.coach.config.AppConfig;
import com.coach.store.ConversationFolder;
import com.coach.store.ConversationScope;
import com.coach.store.ConversationStore;
import com.coach.web.dto.AdminConversationItem;
import com.coach.web.dto.AdminUserItem;
import com.coach.web.dto.ConversationSummary;
import com.coach.web.dto.MessageItem;

/**
 * The cross-user view behind the {@code index.html} admin panel. It lives on its own paths
 * rather than inside {@code /api/conversations}, so a missed branch there can never leak
 * another user's chat. Read-only per user except archiving; writing into another user's
 * chat is the future impersonation feature.
 *
 * <p>Access: {@code coach.admin.anonymous-access=true} (the default) lets anyone in;
 * {@code false} wants a Bearer token whose user has the ADMIN role — 401 without one, 403
 * for any other user. User ids in paths and params must parse as a {@link UUID} (400
 * otherwise), which is also what keeps them from naming anything outside {@code users/}.
 */
@RestController
@RequestMapping("/api/admin")
public class AdminConversationController {

    private final ConversationStore store;
    private final boolean anonymousAccess;

    public AdminConversationController(ConversationStore store, AppConfig config) {
        this.store = store;
        this.anonymousAccess = config.admin().anonymousAccess();
    }

    @GetMapping("/users")
    public List<AdminUserItem> users(Optional<AuthenticatedUser> user) {
        authorize(user);
        return store.listUsers();
    }

    /**
     * No filter: every conversation, legacy and all users'. {@code userId}: only that user's.
     * {@code legacy=true}: only the unowned (legacy) ones; {@code legacy=false}: only owned ones.
     */
    @GetMapping("/conversations")
    public List<AdminConversationItem> conversations(@RequestParam Optional<String> userId,
                                                     @RequestParam Optional<Boolean> legacy,
                                                     Optional<AuthenticatedUser> user) {
        authorize(user);
        if (userId.isPresent() && legacy.isPresent())
            throw new InvalidRequestException("userId and legacy are mutually exclusive");
        if (userId.isPresent())
            return store.listAll(List.of(knownUser(userId.get())));
        if (legacy.isEmpty())
            return store.listAll();
        return legacy.get() ? store.listAll(List.of(ConversationScope.LEGACY)) : store.listAll(store.userScopes());
    }

    @GetMapping("/users/{userId}/conversations/{conversationId}")
    public List<MessageItem> conversation(@PathVariable String userId, @PathVariable String conversationId,
                                          Optional<AuthenticatedUser> user) {
        authorize(user);
        return ConversationHistory.load(folderOf(userId), conversationId);
    }

    @GetMapping("/users/{userId}/conversations/{conversationId}/summary")
    public ConversationSummary summary(@PathVariable String userId, @PathVariable String conversationId,
                                       Optional<AuthenticatedUser> user) {
        authorize(user);
        return folderOf(userId).summary(conversationId)
                .orElseThrow(() -> new ConversationNotFoundException("No summary"));
    }

    @DeleteMapping("/users/{userId}/conversations/{conversationId}")
    public Map<String, Object> deleteConversation(@PathVariable String userId, @PathVariable String conversationId,
                                                  Optional<AuthenticatedUser> user) {
        authorize(user);
        if (!folderOf(userId).archiveConversation(conversationId))
            throw new ConversationNotFoundException("Conversation not found");
        return Map.of("status", "archived", "conversationId", conversationId);
    }

    private void authorize(Optional<AuthenticatedUser> user) {
        if (anonymousAccess) return;
        if (user.isEmpty())
            throw new AdminAccessDeniedException(HttpStatus.UNAUTHORIZED, "Sign in as an admin to use this page");
        if (user.get().isAdmin()) return;
        throw new AdminAccessDeniedException(HttpStatus.FORBIDDEN, "Admin role required");
    }

    private ConversationFolder folderOf(String userId) {
        return store.in(new ConversationScope.User(parseUserId(userId)));
    }

    private ConversationScope.User knownUser(String userId) {
        var id = parseUserId(userId);
        if (store.hasUser(id)) return new ConversationScope.User(id);
        throw new ConversationNotFoundException("User not found");
    }

    private static UUID parseUserId(String userId) {
        try {
            return UUID.fromString(userId);
        } catch (IllegalArgumentException e) {
            throw new InvalidRequestException("Malformed userId: " + userId);
        }
    }
}
