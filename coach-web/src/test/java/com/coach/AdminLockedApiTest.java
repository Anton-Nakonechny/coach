package com.coach;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import com.auth.client.AuthClient;
import com.auth.client.AuthenticatedUser;
import com.coach.anthropic.SdkAnthropicGateway;
import com.coach.anthropic.SdkFileUploadGateway;
import com.coach.docs.DocFetchGateway;
import com.coach.noam.NoamGateway;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

/**
 * {@code /api/admin/**} with {@code coach.admin.anonymous-access=false}: only a Bearer token
 * whose user has the ADMIN role gets in. A separate class because the flag needs its own
 * Spring context; the open mode is covered in {@link ChatApiTest}. Conversations are seeded
 * as files directly — no chat turn (and so no Anthropic call) is needed to list them.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "coach.admin.anonymous-access=false")
class AdminLockedApiTest {

    static final Path CONV_DIR;

    static {
        try {
            CONV_DIR = Files.createTempDirectory("coach-test-admin-locked");
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    static final UUID ADMIN_ID = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
    static final UUID USER_ID = UUID.fromString("11111111-1111-1111-1111-111111111111");

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("coach.conversations-dir", CONV_DIR::toString);
        registry.add("auth.client.base-url", () -> "http://localhost:1");
    }

    @LocalServerPort
    int port;

    @Autowired
    TestRestTemplate rest;

    @MockitoBean
    SdkAnthropicGateway gateway;

    @MockitoBean
    SdkFileUploadGateway fileUploadGateway;

    @MockitoBean
    DocFetchGateway docFetchGateway;

    @MockitoBean
    NoamGateway noamGateway;

    @MockitoBean
    AuthClient authClient;

    final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setUp() throws IOException {
        when(authClient.authenticate("tok-admin")).thenReturn(Optional.of(
                new AuthenticatedUser(ADMIN_ID, "admin@example.com", Set.of(AuthenticatedUser.ADMIN), Optional.empty())));
        when(authClient.authenticate("tok-user")).thenReturn(Optional.of(
                new AuthenticatedUser(USER_ID, "u@example.com", Set.of(), Optional.empty())));
        try (var paths = Files.walk(CONV_DIR)) {
            paths.sorted((a, b) -> b.compareTo(a)).filter(p -> !p.equals(CONV_DIR)).forEach(p -> p.toFile().delete());
        }
        writeConversation(CONV_DIR, "legacy01", "legacy question");
        var userDir = CONV_DIR.resolve("users").resolve(USER_ID.toString());
        writeConversation(userDir, "user01", "user question");
        Files.writeString(userDir.resolve("user.json"),
                "{\"userId\":\"" + USER_ID + "\",\"email\":\"u@example.com\",\"lastSeenAt\":\"2026-11-03T10:00:00Z\"}", UTF_8);
    }

    private static void writeConversation(Path dir, String id, String question) throws IOException {
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(id + ".jsonl"),
                "{\"role\":\"user\",\"content\":\"" + question + "\",\"model\":\"opus-4-8\",\"effort\":null}\n"
                        + "{\"role\":\"assistant\",\"content\":\"ok\",\"model\":\"opus-4-8\",\"effort\":null}\n", UTF_8);
    }

    private ResponseEntity<String> getAs(String token, String path) {
        var headers = new HttpHeaders();
        if (token != null) headers.setBearerAuth(token);
        return rest.exchange("http://localhost:" + port + path, HttpMethod.GET, new HttpEntity<>(headers), String.class);
    }

    private JsonNode json(ResponseEntity<String> resp) throws IOException {
        return mapper.readTree(resp.getBody());
    }

    @Test
    void adminListConversations_lockedNoBearer_returns401() throws IOException {
        var resp = getAs(null, "/api/admin/conversations");

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(json(resp).get("message").asText()).isNotBlank();
    }

    @Test
    void adminListConversations_lockedNonAdmin_returns403() throws IOException {
        var resp = getAs("tok-user", "/api/admin/conversations");

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(json(resp).get("message").asText()).isNotBlank();
    }

    @Test
    void adminListConversations_lockedAdmin_returnsAll() throws IOException {
        var resp = getAs("tok-admin", "/api/admin/conversations");

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(resp).findValuesAsText("conversationId")).containsExactlyInAnyOrder("legacy01", "user01");
    }

    @Test
    void adminListUsers_lockedNoBearer_returns401() {
        assertThat(getAs(null, "/api/admin/users").getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
    }

    @Test
    void adminGetConversation_lockedNonAdmin_returns403() {
        var resp = getAs("tok-user", "/api/admin/users/" + USER_ID + "/conversations/user01");

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
    }

    @Test
    void ownConversations_lockedNonAdmin_stillAllowed() throws IOException {
        var resp = getAs("tok-user", "/api/conversations");

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(resp).findValuesAsText("conversationId")).containsExactly("user01");
    }
}
