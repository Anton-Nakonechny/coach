package com.coach;

import com.auth.client.AuthClient;
import com.auth.client.AuthUnavailableException;
import com.auth.client.AuthenticatedUser;
import com.anthropic.errors.AnthropicIoException;
import com.coach.anthropic.AnthropicBlock;
import com.coach.anthropic.ApiMessage;
import com.coach.anthropic.AttachmentBlock;
import static com.coach.language.LanguageProfile.SPANISH;
import static com.coach.anthropic.MimeType.APPLICATION_PDF;
import static com.coach.anthropic.MimeType.IMAGE_PNG;
import static com.coach.anthropic.MimeType.TEXT_MARKDOWN;
import static com.coach.anthropic.MimeType.TEXT_PLAIN;
import com.coach.anthropic.SdkAnthropicGateway;
import com.coach.anthropic.SdkFileUploadGateway;
import com.coach.anthropic.TextBlock;
import com.coach.anthropic.UploadedFile;
import com.coach.config.AppConfig;
import com.coach.docs.DocFetchGateway;
import com.coach.language.LanguageProfile;
import com.coach.noam.LexemeDraft;
import com.coach.noam.NoamCaller;
import com.coach.noam.NoamGateway;
import com.coach.noam.NoamUnauthorizedException;
import com.coach.noam.NoamUnavailableException;
import com.coach.noam.ProfileStatus;
import com.coach.store.ConversationStore;
import com.coach.word.WordPair;
import com.coach.word.WordSetStore;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import com.coach.web.dto.Role;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static com.coach.language.LanguageProfile.ENGLISH;

/**
 * Black-box end-to-end tests of the Coach HTTP contract — Java port of
 * {@code backend/tests/test_api.py}. The whole owned stack runs for real
 * (controller, request shaping, JSONL persistence in a tmp dir); only the
 * Anthropic and docs-fetch boundaries are faked via Mockito {@code @MockitoBean}s.
 *
 * <p>Status codes follow idiomatic Spring conventions: bad input → 400 (Bean
 * Validation), unknown model → 400, not found → 404, upstream failure → 500.
 * Error bodies are {@code {"message": ...}}.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ExtendWith(OutputCaptureExtension.class)
class ChatApiTest {

    static final Path CONV_DIR;
    static final Path COACHES_DIR;

    static {
        try {
            CONV_DIR = Files.createTempDirectory("coach-test-conv");
            COACHES_DIR = Files.createTempDirectory("coach-test-coaches");
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("coach.conversations-dir", CONV_DIR::toString);
        registry.add("coach.coaches-dir", COACHES_DIR::toString);
        // Small caps so limits can be exercised with tiny inputs (allowed-mime-types
        // stays as configured in application.yml).
        registry.add("coach.upload.max-file-size-bytes", () -> 1024);
        registry.add("coach.upload.max-files-per-message", () -> 5);
        registry.add("coach.upload.max-zip-entries", () -> 10);
        registry.add("coach.upload.max-total-extracted-bytes", () -> 8192);
        // Docs snapshots live under the temp coaches dir; a small cap so truncation
        // can be exercised with modest inputs.
        registry.add("coach.docs.cache-dir", () -> COACHES_DIR.resolve("Claude").resolve("docs").toString());
        registry.add("coach.docs.max-chars", () -> 10000);
        // noam vocabulary platform: baseUrl/profileId are safe to expose to the
        // browser; userId must never leave the server (see the tests below).
        registry.add("coach.noam.base-url", () -> "http://localhost:8080/api/v1");
        registry.add("coach.noam.profile-id", () -> "profile-test-1");
        registry.add("coach.noam.user-id", () -> "user-test-secret");
        // Pin es explicitly: CI copies application.yml.example, whose languages.es block would
        // otherwise win over the flat ids above (the fallback itself is covered by AppConfigTest).
        registry.add("coach.noam.languages.es.profile-id", () -> "profile-test-1");
        registry.add("coach.noam.languages.es.user-id", () -> "user-test-secret");
        registry.add("coach.noam.languages.en.profile-id", () -> "profile-test-en");
        registry.add("coach.noam.languages.en.user-id", () -> "user-test-en-secret");
        // Turns the auth-client auto-config on (Bearer filter + Optional<AuthenticatedUser>
        // resolver). Never called: AuthClient itself is the faked boundary below.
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

    @Autowired
    ConversationStore store;

    @Autowired
    AppConfig appConfig;

    @Autowired
    WordSetStore wordSetStore;

    private final Deque<List<AnthropicBlock>> pendingResponses = new ArrayDeque<>();
    private final List<GatewayCall> gatewayCalls = new ArrayList<>();
    private final List<FakeUpload> uploads = new ArrayList<>();
    private final List<String> deleted = new ArrayList<>();
    private final List<URI> docFetches = new ArrayList<>();
    private int uploadSeq;
    final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void setUp() throws IOException {
        doAnswer(inv -> {
            gatewayCalls.add(new GatewayCall(
                inv.getArgument(0), inv.getArgument(1), inv.getArgument(2),
                List.copyOf(inv.getArgument(3)), Map.copyOf(inv.getArgument(4))));
            return pendingResponses.isEmpty()
                ? List.of(new AnthropicBlock("text", "(no scripted response)"))
                : pendingResponses.poll();
        }).when(gateway).createMessage(any(), anyInt(), any(), any(), any());
        doAnswer(inv -> {
            String fn = inv.getArgument(0);
            String mt = inv.getArgument(1);
            byte[] bytes = inv.getArgument(2);
            uploads.add(new FakeUpload(fn, mt, bytes.length));
            return new UploadedFile(String.format("file_test_%04d", ++uploadSeq), mt, fn);
        }).when(fileUploadGateway).upload(any(), any(), any());
        doAnswer(inv -> { deleted.add(inv.getArgument(0, String.class)); return null; })
                .when(fileUploadGateway).delete(any());
        when(authClient.authenticate(TOKEN_U)).thenReturn(Optional.of(
                new AuthenticatedUser(USER_U, "u@example.com", Set.of(), Optional.empty())));
        when(authClient.authenticate(TOKEN_V)).thenReturn(Optional.of(
                new AuthenticatedUser(USER_V, "v@example.com", Set.of(), Optional.empty())));
        wipeDirectory(CONV_DIR);
        wipeDirectory(COACHES_DIR);
    }

    private static void wipeDirectory(Path dir) throws IOException {
        if (!Files.exists(dir)) return;
        try (var paths = Files.walk(dir)) {
            paths.sorted((a, b) -> b.compareTo(a))
                    .filter(p -> !p.equals(dir))
                    .forEach(p -> {
                        try {
                            Files.delete(p);
                        } catch (IOException e) {
                            throw new RuntimeException(e);
                        }
                    });
        }
    }

    // ----------------------------------------------------------------------- //
    // Helpers
    // ----------------------------------------------------------------------- //

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private ResponseEntity<String> postChat(Map<String, Object> body) {
        return rest.postForEntity(url("/api/chat"), body, String.class);
    }

    /** A file part for a multipart chat request. */
    record PartFile(String filename, String contentType, byte[] bytes) { }

    record GatewayCall(String modelId, int maxTokens, String system, List<ApiMessage> messages,
                       Map<String, Object> extraBody) {}

    record FakeUpload(String filename, String mediaType, int byteLength) {}

    /** POST {@code /api/chat} as multipart: a JSON {@code request} part + {@code files} parts. */
    private ResponseEntity<String> postChatMultipart(Map<String, Object> request, List<PartFile> files) {
        MultiValueMap<String, Object> parts = new LinkedMultiValueMap<>();

        HttpHeaders jsonHeaders = new HttpHeaders();
        jsonHeaders.setContentType(MediaType.APPLICATION_JSON);
        try {
            parts.add("request", new HttpEntity<>(mapper.writeValueAsString(request), jsonHeaders));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        for (PartFile pf : files) {
            HttpHeaders h = new HttpHeaders();
            h.setContentType(MediaType.parseMediaType(pf.contentType()));
            ByteArrayResource res = new ByteArrayResource(pf.bytes()) {
                @Override
                public String getFilename() {
                    return pf.filename();
                }
            };
            parts.add("files", new HttpEntity<>(res, h));
        }

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        return rest.postForEntity(url("/api/chat"), new HttpEntity<>(parts, headers), String.class);
    }

    private JsonNode json(ResponseEntity<String> resp) {
        try {
            return mapper.readTree(resp.getBody());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static Map<String, Object> chatBody(String message, String model, String effort, String conversationId) {
        Map<String, Object> body = new HashMap<>();
        body.put("message", message);
        if (model != null) body.put("model", model);
        if (effort != null) body.put("effort", effort);
        if (conversationId != null) body.put("conversationId", conversationId);
        return body;
    }

    private List<String> roles(GatewayCall call) {
        return call.messages().stream().map(ApiMessage::role).toList();
    }

    /** Concatenated text of a turn's {@link TextBlock}s (ignores attachment blocks). */
    private String textOf(ApiMessage message) {
        return message.content().stream()
                .filter(b -> b instanceof TextBlock)
                .map(b -> ((TextBlock) b).text())
                .collect(Collectors.joining());
    }

    /** The last (most recent) message sent to the gateway on the latest call. */
    private ApiMessage lastUserMessage() {
        GatewayCall call = gatewayCalls.get(gatewayCalls.size() - 1);
        return call.messages().get(call.messages().size() - 1);
    }

    /** Build an in-memory zip from alternating {@code name, content} arguments. */
    private static byte[] zip(String... nameThenContentPairs) {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bos)) {
            for (int i = 0; i < nameThenContentPairs.length; i += 2) {
                zos.putNextEntry(new ZipEntry(nameThenContentPairs[i]));
                zos.write(nameThenContentPairs[i + 1].getBytes(UTF_8));
                zos.closeEntry();
            }
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        return bos.toByteArray();
    }

    private void queueText(String text) {
        pendingResponses.add(List.of(new AnthropicBlock("text", text)));
    }

    private void queueBlocks(AnthropicBlock... blocks) {
        pendingResponses.add(List.of(blocks));
    }

    // ----------------------------------------------------------------------- //
    // Chat flow + persistence
    // ----------------------------------------------------------------------- //

    @Test
    void chatMintsConversationAndReturnsAnswer() {
        queueText("Hello there.");

        ResponseEntity<String> resp = postChat(chatBody("hi", "opus-4-8", null, null));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode body = json(resp);
        assertThat(body.get("answer").asText()).isEqualTo("Hello there.");
        assertThat(body.get("model").asText()).isEqualTo("opus-4-8");
        assertThat(body.get("conversationId").asText()).isNotBlank();
    }

    @Test
    void chatPersistsBothTurnsAsJsonl() throws IOException {
        queueText("an answer");

        String cid = json(postChat(chatBody("a question", "sonnet-4-6", "high", null)))
                .get("conversationId").asText();

        List<String> lines = Files.readAllLines(CONV_DIR.resolve(cid + ".jsonl"));
        assertThat(lines).hasSize(2);
        JsonNode userRec = mapper.readTree(lines.get(0));
        JsonNode asstRec = mapper.readTree(lines.get(1));
        assertThat(userRec.get("role").asText()).isEqualTo("user");
        assertThat(asstRec.get("role").asText()).isEqualTo("assistant");
        assertThat(userRec.get("content").asText()).isEqualTo("a question");
        assertThat(asstRec.get("content").asText()).isEqualTo("an answer");
        // Metadata captured on every line.
        assertThat(userRec.get("model").asText()).isEqualTo("sonnet-4-6");
        assertThat(userRec.get("effort").asText()).isEqualTo("high");
        assertThat(asstRec.get("ts").asText()).isNotBlank();
    }

    @Test
    void chatReusesConversationAndResendsFullHistory() {
        queueText("first");
        queueText("second");

        String cid = json(postChat(chatBody("q1", "opus-4-8", null, null)))
                .get("conversationId").asText();
        ResponseEntity<String> second = postChat(chatBody("q2", "opus-4-8", null, cid));

        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(second).get("conversationId").asText()).isEqualTo(cid);
        assertThat(store.loadMessages(cid)).hasSize(4);
        GatewayCall secondCall = gatewayCalls.get(1);
        assertThat(roles(secondCall)).containsExactly("user", "assistant", "user");
        assertThat(textOf(secondCall.messages().get(0))).isEqualTo("q1");
        assertThat(textOf(secondCall.messages().get(2))).isEqualTo("q2");
    }

    @Test
    void chatJoinsOnlyTextBlocks() {
        queueBlocks(
                new AnthropicBlock("thinking", ""),
                new AnthropicBlock("text", "Part one. "),
                new AnthropicBlock("text", "Part two."));

        String answer = json(postChat(chatBody("hi", "opus-4-8", null, null)))
                .get("answer").asText();

        assertThat(answer).isEqualTo("Part one. Part two.");
    }

    // ----------------------------------------------------------------------- //
    // Attachments
    // ----------------------------------------------------------------------- //

    @Test
    void chatWithImageAttachmentUploadsAndSendsImageBlock() {
        queueText("I see a red square.");
        byte[] png = {(byte) 0x89, 'P', 'N', 'G', 0, 0, 0, 1};

        ResponseEntity<String> resp = postChatMultipart(
                chatBody("what is this?", "opus-4-8", null, null),
                List.of(new PartFile("square.png", "image/png", png)));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);

        // Uploaded to the (faked) Files API exactly once, with the right name + type.
        assertThat(uploads).singleElement().satisfies(u -> {
            assertThat(u.filename()).isEqualTo("square.png");
            assertThat(u.mediaType()).isEqualTo("image/png");
        });

        // Claude received a text block + an image block referencing the returned file_id.
        GatewayCall call = gatewayCalls.get(gatewayCalls.size() - 1);
        ApiMessage lastUser = call.messages().get(call.messages().size() - 1);
        assertThat(lastUser.role()).isEqualTo("user");
        assertThat(lastUser.content()).containsExactly(
                new TextBlock("what is this?"),
                new AttachmentBlock("file_test_0001", IMAGE_PNG, "square.png",
                        AttachmentBlock.Kind.IMAGE));
    }

    @Test
    void chatWithPdfSendsDocumentBlock() {
        queueText("ok");

        postChatMultipart(chatBody("summarize", "opus-4-8", null, null),
                List.of(new PartFile("doc.pdf", "application/pdf", new byte[]{'%', 'P', 'D', 'F'})));

        assertThat(lastUserMessage().content()).containsExactly(
                new TextBlock("summarize"),
                new AttachmentBlock("file_test_0001", APPLICATION_PDF, "doc.pdf",
                        AttachmentBlock.Kind.DOCUMENT));
    }

    @Test
    void chatWithTextFileSendsDocumentBlock() {
        queueText("ok");

        postChatMultipart(chatBody("review", "opus-4-8", null, null),
                List.of(new PartFile("notes.md", "text/markdown", "# hi".getBytes(UTF_8))));

        assertThat(lastUserMessage().content()).containsExactly(
                new TextBlock("review"),
                new AttachmentBlock("file_test_0001", TEXT_MARKDOWN, "notes.md",
                        AttachmentBlock.Kind.DOCUMENT));
    }

    @Test
    void imageVsDocumentSelectedByMime() {
        queueText("ok");

        postChatMultipart(chatBody("both", "opus-4-8", null, null),
                List.of(new PartFile("a.png", "image/png", new byte[]{1}),
                        new PartFile("b.pdf", "application/pdf", new byte[]{2})));

        assertThat(lastUserMessage().content()).containsExactly(
                new TextBlock("both"),
                new AttachmentBlock("file_test_0001", IMAGE_PNG, "a.png",
                        AttachmentBlock.Kind.IMAGE),
                new AttachmentBlock("file_test_0002", APPLICATION_PDF, "b.pdf",
                        AttachmentBlock.Kind.DOCUMENT));
    }

    @Test
    void attachmentsPersistedInJsonl() throws IOException {
        queueText("ok");

        String cid = json(postChatMultipart(chatBody("look", "opus-4-8", null, null),
                List.of(new PartFile("a.png", "image/png", new byte[]{1}))))
                .get("conversationId").asText();

        List<String> lines = Files.readAllLines(CONV_DIR.resolve(cid + ".jsonl"));
        JsonNode userRec = mapper.readTree(lines.get(0));
        assertThat(userRec.get("content").asText()).isEqualTo("look");
        JsonNode atts = userRec.get("attachments");
        assertThat(atts).isNotNull();
        assertThat(atts).hasSize(1);
        assertThat(atts.get(0).get("fileId").asText()).isEqualTo("file_test_0001");
        assertThat(atts.get(0).get("filename").asText()).isEqualTo("a.png");
        assertThat(atts.get(0).get("mediaType").asText()).isEqualTo("image/png");
        assertThat(atts.get(0).get("kind").asText()).isEqualTo("IMAGE");
    }

    @Test
    void historyResendReReferencesFileIdsWithoutReupload() {
        queueText("first");
        queueText("second");

        String cid = json(postChatMultipart(chatBody("q1 with file", "opus-4-8", null, null),
                List.of(new PartFile("a.png", "image/png", new byte[]{1}))))
                .get("conversationId").asText();
        postChat(chatBody("q2", "opus-4-8", null, cid));

        // Only one upload ever happened — the resent history re-references the file_id.
        assertThat(uploads).hasSize(1);
        GatewayCall secondCall = gatewayCalls.get(1);
        ApiMessage firstUser = secondCall.messages().get(0);
        assertThat(firstUser.content()).containsExactly(
                new TextBlock("q1 with file"),
                new AttachmentBlock("file_test_0001", IMAGE_PNG, "a.png",
                        AttachmentBlock.Kind.IMAGE));
    }

    @Test
    void fileOnlyTurnIsAllowed() {
        queueText("I see it.");

        ResponseEntity<String> resp = postChatMultipart(
                chatBody(null, "opus-4-8", null, null),
                List.of(new PartFile("a.png", "image/png", new byte[]{1})));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        // Just the image block — no empty text block when there's no message.
        assertThat(lastUserMessage().content()).containsExactly(
                new AttachmentBlock("file_test_0001", IMAGE_PNG, "a.png",
                        AttachmentBlock.Kind.IMAGE));
    }

    // ----------------------------------------------------------------------- //
    // Zip expansion + upload security
    // ----------------------------------------------------------------------- //

    @Test
    void zipExpandsIntoIndividualAttachmentsIncludingNested() {
        queueText("ok");
        byte[] zip = zip("top.txt", "a", "sub/nested.txt", "b");

        postChatMultipart(chatBody("here", "opus-4-8", null, null),
                List.of(new PartFile("bundle.zip", "application/zip", zip)));

        // Two files uploaded (including the nested one); the zip itself is not uploaded.
        // The nested entry is flattened to its basename so the Files API filename has no '/'.
        assertThat(uploads).hasSize(2);
        assertThat(uploads.stream().map(FakeUpload::filename))
                .containsExactly("top.txt", "nested.txt");
        assertThat(lastUserMessage().content()).containsExactly(
                new TextBlock("here"),
                new AttachmentBlock("file_test_0001", TEXT_PLAIN, "top.txt",
                        AttachmentBlock.Kind.DOCUMENT),
                new AttachmentBlock("file_test_0002", TEXT_PLAIN, "nested.txt",
                        AttachmentBlock.Kind.DOCUMENT));
    }

    @Test
    void filenameWithForbiddenCharactersIsSanitizedBeforeUpload() {
        queueText("ok");

        // Accented + punctuation the Files API rejects: diacritics fold to ASCII,
        // ':' becomes '_'. So "café: report.png" -> "cafe_ report.png".
        postChatMultipart(chatBody("what is this?", "opus-4-8", null, null),
                List.of(new PartFile("café: report.png", "image/png", new byte[]{(byte) 0x89, 'P', 'N', 'G'})));

        assertThat(uploads).singleElement().satisfies(u ->
                assertThat(u.filename()).isEqualTo("cafe_ report.png"));
        assertThat(lastUserMessage().content()).containsExactly(
                new TextBlock("what is this?"),
                new AttachmentBlock("file_test_0001", IMAGE_PNG, "cafe_ report.png",
                        AttachmentBlock.Kind.IMAGE));
    }

    @Test
    void zipSkipsMacOsMetadataEntries() {
        queueText("ok");
        // A Finder-created zip bundles a __MACOSX/ tree of AppleDouble (._*) resource-fork
        // files plus .DS_Store — none of which are real attachments.
        byte[] zip = zip(
                "__MACOSX/._photo.png", "appledouble-junk",
                ".DS_Store", "ds-junk",
                "docs/._notes.txt", "appledouble-junk",
                "photo.png", "real");

        postChatMultipart(chatBody("here", "opus-4-8", null, null),
                List.of(new PartFile("bundle.zip", "application/zip", zip)));

        // Only the genuine file is uploaded; the macOS cruft is silently dropped.
        assertThat(uploads).singleElement().satisfies(u ->
                assertThat(u.filename()).isEqualTo("photo.png"));
    }

    @Test
    void zipSlipEntryRejectedWith400() {
        byte[] zip = zip("../evil.txt", "x");

        ResponseEntity<String> resp = postChatMultipart(chatBody("m", "opus-4-8", null, null),
                List.of(new PartFile("bad.zip", "application/zip", zip)));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(uploads).isEmpty();
    }

    @Test
    void nestedZipRejectedWith400() {
        byte[] zip = zip("inner.zip", "whatever");

        ResponseEntity<String> resp = postChatMultipart(chatBody("m", "opus-4-8", null, null),
                List.of(new PartFile("outer.zip", "application/zip", zip)));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(uploads).isEmpty();
    }

    @Test
    void zipTotalExtractedSizeCapReturns400() {
        String oneKb = "a".repeat(1000);
        String[] pairs = new String[18]; // 9 entries × 1000 bytes = 9000 > 8192 cap
        for (int i = 0; i < 9; i++) {
            pairs[i * 2] = "e" + i + ".txt";
            pairs[i * 2 + 1] = oneKb;
        }
        byte[] zip = zip(pairs);

        ResponseEntity<String> resp = postChatMultipart(chatBody("m", "opus-4-8", null, null),
                List.of(new PartFile("big.zip", "application/zip", zip)));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(uploads).isEmpty();
    }

    @Test
    void disallowedEntryInsideZipRejectsWholeRequest() {
        byte[] zip = zip("ok.txt", "x", "bad.exe", "y");

        ResponseEntity<String> resp = postChatMultipart(chatBody("m", "opus-4-8", null, null),
                List.of(new PartFile("mix.zip", "application/zip", zip)));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(uploads).isEmpty();
    }

    @Test
    void fileTooLargeReturns400() {
        ResponseEntity<String> resp = postChatMultipart(chatBody("m", "opus-4-8", null, null),
                List.of(new PartFile("big.txt", "text/plain", new byte[2000])));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(uploads).isEmpty();
    }

    @Test
    void tooManyFilesReturns400() {
        List<PartFile> six = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            six.add(new PartFile("f" + i + ".png", "image/png", new byte[]{1}));
        }

        ResponseEntity<String> resp = postChatMultipart(chatBody("m", "opus-4-8", null, null), six);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(uploads).isEmpty();
    }

    @Test
    void disallowedTypeReturns400() {
        ResponseEntity<String> resp = postChatMultipart(chatBody("m", "opus-4-8", null, null),
                List.of(new PartFile("bad.exe", "application/octet-stream", new byte[]{1})));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(uploads).isEmpty();
    }

    @Test
    void archivingConversationDeletesUploadedFiles() {
        queueText("ok");
        String cid = json(postChatMultipart(chatBody("look", "opus-4-8", null, null),
                List.of(new PartFile("a.png", "image/png", new byte[]{1}))))
                .get("conversationId").asText();

        rest.exchange(url("/api/conversations/" + cid), HttpMethod.DELETE, null, String.class);

        assertThat(deleted).containsExactly("file_test_0001");
    }

    @Test
    void getConversationReturnsAttachmentMetadata() {
        queueText("ok");
        String cid = json(postChatMultipart(chatBody("look", "opus-4-8", null, null),
                List.of(new PartFile("a.png", "image/png", new byte[]{1}))))
                .get("conversationId").asText();

        JsonNode messages = json(rest.getForEntity(url("/api/conversations/" + cid), String.class));
        JsonNode atts = messages.get(0).get("attachments");
        assertThat(atts).hasSize(1);
        assertThat(atts.get(0).get("fileId").asText()).isEqualTo("file_test_0001");
        assertThat(atts.get(0).get("filename").asText()).isEqualTo("a.png");
        assertThat(atts.get(0).get("mediaType").asText()).isEqualTo("image/png");
        assertThat(atts.get(0).get("kind").asText()).isEqualTo("IMAGE");
        // Assistant turn carries no attachments.
        assertThat(messages.get(1).get("attachments")).isEmpty();
    }

    // ----------------------------------------------------------------------- //
    // Per-model request shaping — the "ignored if not applicable" rule
    // ----------------------------------------------------------------------- //

    @Test
    void effortCapableModelSendsThinkingAndEffort() {
        queueText("ok");

        postChat(chatBody("hi", "opus-4-8", "max", null));

        GatewayCall sent = gatewayCalls.get(gatewayCalls.size() - 1);
        assertThat(sent.modelId()).isEqualTo("claude-opus-4-8");
        assertThat(sent.maxTokens()).isEqualTo(16000);
        assertThat(sent.extraBody()).isEqualTo(Map.of(
                "thinking", Map.of("type", "adaptive"),
                "output_config", Map.of("effort", "max")));
    }

    @Test
    void haikuOmitsEffortAndThinking() {
        queueText("ok");

        postChat(chatBody("hi", "haiku-4-5", "high", null));

        GatewayCall sent = gatewayCalls.get(gatewayCalls.size() - 1);
        assertThat(sent.modelId()).isEqualTo("claude-haiku-4-5");
        assertThat(sent.extraBody()).isEmpty();
    }

    @Test
    void effortCapableModelWithoutEffortStillSendsThinking() {
        queueText("ok");

        postChat(chatBody("hi", "opus-4-8", null, null));

        GatewayCall sent = gatewayCalls.get(gatewayCalls.size() - 1);
        assertThat(sent.extraBody()).isEqualTo(Map.of("thinking", Map.of("type", "adaptive")));
    }

    @Test
    void unknownEffortValueIsDropped() {
        queueText("ok");

        postChat(chatBody("hi", "opus-4-8", "ludicrous", null));

        GatewayCall sent = gatewayCalls.get(gatewayCalls.size() - 1);
        assertThat(sent.extraBody()).isEqualTo(Map.of("thinking", Map.of("type", "adaptive")));
    }

    @Test
    void sonnetSendsThinkingAndEffort() {
        queueText("ok");

        postChat(chatBody("hi", "sonnet-4-6", "high", null));

        GatewayCall sent = gatewayCalls.get(gatewayCalls.size() - 1);
        assertThat(sent.modelId()).isEqualTo("claude-sonnet-4-6");
        assertThat(sent.extraBody()).isEqualTo(Map.of(
                "thinking", Map.of("type", "adaptive"),
                "output_config", Map.of("effort", "high")));
    }

    @Test
    void sonnet55SendsThinkingAndEffort() {
        queueText("ok");

        postChat(chatBody("hi", "sonnet-5-5", "high", null));

        GatewayCall sent = gatewayCalls.get(gatewayCalls.size() - 1);
        assertThat(sent.modelId()).isEqualTo("claude-sonnet-5-5");
        assertThat(sent.extraBody()).isEqualTo(Map.of(
                "thinking", Map.of("type", "adaptive"),
                "output_config", Map.of("effort", "high")));
    }

    @Test
    void opus55SendsThinkingAndEffort() {
        queueText("ok");

        postChat(chatBody("hi", "opus-5-5", "max", null));

        GatewayCall sent = gatewayCalls.get(gatewayCalls.size() - 1);
        assertThat(sent.modelId()).isEqualTo("claude-opus-5-5");
        assertThat(sent.extraBody()).isEqualTo(Map.of(
                "thinking", Map.of("type", "adaptive"),
                "output_config", Map.of("effort", "max")));
    }

    @Test
    void haiku55OmitsEffortAndThinking() {
        queueText("ok");

        postChat(chatBody("hi", "haiku-5-5", "high", null));

        GatewayCall sent = gatewayCalls.get(gatewayCalls.size() - 1);
        assertThat(sent.modelId()).isEqualTo("claude-haiku-5-5");
        assertThat(sent.extraBody()).isEmpty();
    }

    // ----------------------------------------------------------------------- //
    // Models endpoint
    // ----------------------------------------------------------------------- //

    @Test
    void modelsEndpointListsEightModels() {
        JsonNode body = json(rest.getForEntity(url("/api/models"), String.class));

        List<String> keys = new java.util.ArrayList<>();
        Map<String, Boolean> effortSupport = new HashMap<>();
        for (JsonNode m : body.get("models")) {
            keys.add(m.get("key").asText());
            effortSupport.put(m.get("key").asText(), m.get("supportsEffort").asBoolean());
        }
        assertThat(keys).containsExactly(
                "sonnet-4-6", "sonnet-5", "sonnet-5-5",
                "opus-4-8", "opus-5-5",
                "fable-5",
                "haiku-4-5", "haiku-5-5");
        assertThat(effortSupport.get("opus-4-8")).isTrue();
        assertThat(effortSupport.get("sonnet-5-5")).isTrue();
        assertThat(effortSupport.get("opus-5-5")).isTrue();
        assertThat(effortSupport.get("haiku-4-5")).isFalse();
        assertThat(effortSupport.get("haiku-5-5")).isFalse();

        List<String> effortLevels = new java.util.ArrayList<>();
        body.get("effortLevels").forEach(n -> effortLevels.add(n.asText()));
        assertThat(effortLevels).containsExactly("low", "medium", "high", "max");
        assertThat(body.get("defaultModel").asText()).isEqualTo("haiku-5-5");
    }

    @Test
    void modelsEndpointAllFieldsPerModel() {
        JsonNode body = json(rest.getForEntity(url("/api/models"), String.class));
        Map<String, JsonNode> byKey = new HashMap<>();
        for (JsonNode m : body.get("models")) {
            byKey.put(m.get("key").asText(), m);
        }

        JsonNode sonnet = byKey.get("sonnet-4-6");
        assertThat(sonnet.get("id").asText()).isEqualTo("claude-sonnet-4-6");
        assertThat(sonnet.get("label").asText()).isEqualTo("Sonnet 4.6");
        assertThat(sonnet.get("supportsEffort").asBoolean()).isTrue();
        assertThat(sonnet.get("adaptiveThinking").asBoolean()).isTrue();

        JsonNode fable = byKey.get("fable-5");
        assertThat(fable.get("id").asText()).isEqualTo("claude-fable-5");
        assertThat(fable.get("label").asText()).isEqualTo("Fable 5");
        assertThat(fable.get("supportsEffort").asBoolean()).isTrue();
        assertThat(fable.get("adaptiveThinking").asBoolean()).isTrue();

        JsonNode haiku = byKey.get("haiku-4-5");
        assertThat(haiku.get("supportsEffort").asBoolean()).isFalse();
        assertThat(haiku.get("adaptiveThinking").asBoolean()).isFalse();

        JsonNode sonnet55 = byKey.get("sonnet-5-5");
        assertThat(sonnet55.get("id").asText()).isEqualTo("claude-sonnet-5-5");
        assertThat(sonnet55.get("label").asText()).isEqualTo("Sonnet 5.5");
        assertThat(sonnet55.get("supportsEffort").asBoolean()).isTrue();
        assertThat(sonnet55.get("adaptiveThinking").asBoolean()).isTrue();

        JsonNode opus55 = byKey.get("opus-5-5");
        assertThat(opus55.get("id").asText()).isEqualTo("claude-opus-5-5");
        assertThat(opus55.get("label").asText()).isEqualTo("Opus 5.5");
        assertThat(opus55.get("supportsEffort").asBoolean()).isTrue();
        assertThat(opus55.get("adaptiveThinking").asBoolean()).isTrue();

        JsonNode haiku55 = byKey.get("haiku-5-5");
        assertThat(haiku55.get("id").asText()).isEqualTo("claude-haiku-5-5");
        assertThat(haiku55.get("label").asText()).isEqualTo("Haiku 5.5");
        assertThat(haiku55.get("supportsEffort").asBoolean()).isFalse();
        assertThat(haiku55.get("adaptiveThinking").asBoolean()).isFalse();
    }

    // ----------------------------------------------------------------------- //
    // History endpoints
    // ----------------------------------------------------------------------- //

    @Test
    void listConversationsNewestFirstWithPreview() {
        queueText("a1");
        queueText("a2");

        postChat(chatBody("older question", "opus-4-8", null, null));
        postChat(chatBody("newer question", "opus-4-8", null, null));

        JsonNode items = json(rest.getForEntity(url("/api/conversations"), String.class));
        assertThat(items).hasSize(2);
        assertThat(items.get(0).get("preview").asText()).isEqualTo("newer question");
        assertThat(items.get(1).get("preview").asText()).isEqualTo("older question");
        items.forEach(item -> assertThat(item.get("conversationId").asText()).isNotBlank());
    }

    @Test
    void getConversationRehydratesMessages() {
        queueText("the answer");
        String cid = json(postChat(chatBody("the question", "sonnet-4-6", null, null)))
                .get("conversationId").asText();

        JsonNode messages = json(rest.getForEntity(url("/api/conversations/" + cid), String.class));

        assertThat(messages.findValuesAsText("role")).containsExactly("user", "assistant");
        assertThat(messages.get(0).get("content").asText()).isEqualTo("the question");
        assertThat(messages.get(1).get("model").asText()).isEqualTo("sonnet-4-6");
    }

    @Test
    void historyRoleFieldIsLowercase() {
        queueText("the answer");
        String cid = json(postChat(chatBody("the question", "sonnet-4-6", null, null)))
                .get("conversationId").asText();

        JsonNode messages = json(rest.getForEntity(url("/api/conversations/" + cid), String.class));

        assertThat(messages.get(0).get("role").asText()).isEqualTo("user");
        assertThat(messages.get(1).get("role").asText()).isEqualTo("assistant");
    }

    @Test
    void getUnknownConversationReturns404() {
        ResponseEntity<String> resp = rest.getForEntity(url("/api/conversations/does-not-exist"), String.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ----------------------------------------------------------------------- //
    // Error handling
    // ----------------------------------------------------------------------- //

    // ----------------------------------------------------------------------- //
    // Replayed turns (offline outbox)
    // ----------------------------------------------------------------------- //

    /**
     * A dropped connection is indistinguishable, client-side, from one that never
     * opened: {@code fetch()} rejects with the same TypeError whether the request
     * was never sent or the answer was lost on the way back. The client therefore
     * replays turns the server may already have taken, and the turn id is how the
     * server recognises the second copy.
     */
    @Test
    void aReplayedTurnIsAnsweredOnceAndPersistedOnce() throws IOException {
        queueText("first answer");
        queueText("an answer that must never be handed out");
        Map<String, Object> body = chatBody("hola", "sonnet-4-6", null, null);
        body.put("clientTurnId", "replayed-turn");

        JsonNode first = json(postChat(body));
        ResponseEntity<String> replay = postChat(body);

        assertThat(replay.getStatusCode()).isEqualTo(HttpStatus.OK);
        String cid = first.get("conversationId").asText();
        assertThat(json(replay).get("conversationId").asText()).isEqualTo(cid);
        assertThat(json(replay).get("answer").asText()).isEqualTo("first answer");
        assertThat(gatewayCalls).hasSize(1);
        assertThat(Files.readAllLines(CONV_DIR.resolve(cid + ".jsonl"))).hasSize(2);
        assertThat(CONV_DIR.toFile().list()).hasSize(1);
    }

    @Test
    void onlyAMatchingTurnIdCountsAsAReplay() throws IOException {
        queueText("uno");
        queueText("dos");
        queueText("tres");
        Map<String, Object> first = chatBody("hola", "sonnet-4-6", null, null);
        first.put("clientTurnId", "distinct-turn-1");
        String cid = json(postChat(first)).get("conversationId").asText();

        Map<String, Object> second = chatBody("otra vez", "sonnet-4-6", null, cid);
        second.put("clientTurnId", "distinct-turn-2");
        postChat(second);
        // No id at all is the older contract, and every such turn is its own.
        postChat(chatBody("y otra", "sonnet-4-6", null, cid));

        assertThat(gatewayCalls).hasSize(3);
        assertThat(Files.readAllLines(CONV_DIR.resolve(cid + ".jsonl"))).hasSize(6);
    }

    @Test
    void aReplayRedirectedToAnotherConversationIsNotServedTheOldAnswer() throws IOException {
        queueText("uno");
        queueText("dos");
        queueText("tres");
        Map<String, Object> opener = chatBody("hola", "sonnet-4-6", null, null);
        opener.put("clientTurnId", "redirected-turn");
        String stranded = json(postChat(opener)).get("conversationId").asText();

        // The client never learned of that mint — the answer was lost on the way
        // back — so it went on to start a conversation of its own and only then
        // replayed the turn, into that one.
        String adopted = json(postChat(chatBody("directa", "sonnet-4-6", null, null)))
                .get("conversationId").asText();
        Map<String, Object> replay = chatBody("hola", "sonnet-4-6", null, adopted);
        replay.put("clientTurnId", "redirected-turn");

        JsonNode resp = json(postChat(replay));

        // Answering on the id alone would hand back a conversation the client
        // never asked for, and it would repoint the whole chat at it.
        assertThat(stranded).isNotEqualTo(adopted);
        assertThat(resp.get("conversationId").asText()).isEqualTo(adopted);
        assertThat(Files.readAllLines(CONV_DIR.resolve(adopted + ".jsonl"))).hasSize(4);
    }

    @Test
    void aFailedTurnIsNotRememberedAsAnAnswer() {
        doThrow(new RuntimeException("upstream boom")).when(gateway).createMessage(any(), anyInt(), any(), any(), any());
        Map<String, Object> body = chatBody("hola", "sonnet-4-6", null, null);
        body.put("clientTurnId", "failed-turn");

        assertThat(postChat(body).getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);

        // The turn was never answered, so the id must not stand in the way of the
        // retry the client is entitled to make.
        assertThat(postChat(body).getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        verify(gateway, times(2)).createMessage(any(), anyInt(), any(), any(), any());
    }

    @Test
    void unknownModelReturns400() {
        ResponseEntity<String> resp = postChat(chatBody("hi", "gpt-9000", null, null));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(resp).get("message").asText()).contains("gpt-9000");
    }

    @Test
    void unknownRouteReturns404() {
        ResponseEntity<String> resp = rest.getForEntity(url("/no-such-route"), String.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(json(resp).get("message").asText()).isNotBlank();
    }

    @Test
    void upstreamErrorPropagatesAs500() {
        doThrow(new RuntimeException("upstream boom")).when(gateway).createMessage(any(), anyInt(), any(), any(), any());

        ResponseEntity<String> resp = postChat(chatBody("hi", "opus-4-8", null, null));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(json(resp).get("message").asText()).contains("upstream boom");
    }

    @Test
    void anthropicTimeoutPropagatesAs500() {
        doThrow(new RuntimeException("Request timed out")).when(gateway).createMessage(any(), anyInt(), any(), any(), any());

        ResponseEntity<String> resp = postChat(chatBody("hi", "opus-4-8", null, null));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
    }

    @Test
    void requestTimeoutConfig_bindsFromProperty() {
        assertThat(appConfig.requestTimeout()).isGreaterThan(java.time.Duration.ZERO);
    }

    @Test
    void fileUpload_uncheckedIoException_returnsNestedCauseInBody() {
        doThrow(new java.io.UncheckedIOException("outer-wrap", new java.io.IOException("disk-full-inner")))
                .when(fileUploadGateway).upload(any(), any(), any());

        ResponseEntity<String> resp = postChatMultipart(
                chatBody("review", "opus-4-8", null, null),
                List.of(new PartFile("img.png", "image/png", new byte[]{(byte) 0x89, 'P', 'N', 'G'})));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(json(resp).get("message").asText()).contains("disk-full-inner");
    }

    @Test
    void fileUpload_ioExceptionWithoutMessage_returnsJsonErrorBody() {
        doThrow(new java.io.UncheckedIOException(new java.io.EOFException()))
                .when(fileUploadGateway).upload(any(), any(), any());

        ResponseEntity<String> resp = postChatMultipart(
                chatBody("review", "opus-4-8", null, null),
                List.of(new PartFile("img.png", "image/png", new byte[]{(byte) 0x89, 'P', 'N', 'G'})));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(json(resp).get("message").asText()).isNotBlank();
    }

    @Test
    void anthropicSdkIoException_returnsJsonBodyAsBadGateway() {
        doThrow(new AnthropicIoException("connection reset by peer"))
                .when(gateway).createMessage(any(), anyInt(), any(), any(), any());

        ResponseEntity<String> resp = postChat(chatBody("review", "opus-4-8", null, null));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        assertThat(json(resp).get("message").asText()).contains("connection reset by peer");
    }

    // ----------------------------------------------------------------------- //
    // Input validation (idiomatic Spring → 400, where FastAPI returned 422)
    // ----------------------------------------------------------------------- //

    @Test
    void missingMessageFieldReturns400() {
        Map<String, Object> body = new HashMap<>();
        body.put("model", "opus-4-8");
        ResponseEntity<String> resp = rest.postForEntity(url("/api/chat"), body, String.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void missingModelFieldUsesDefault() {
        queueText("ok");

        Map<String, Object> body = new HashMap<>();
        body.put("message", "hi");
        ResponseEntity<String> resp = rest.postForEntity(url("/api/chat"), body, String.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(resp).get("model").asText()).isEqualTo("haiku-5-5");
    }

    @Test
    void emptyMessageReturns400() {
        ResponseEntity<String> resp = postChat(chatBody("", "opus-4-8", null, null));
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void whitespaceMessageReturns400() {
        ResponseEntity<String> resp = postChat(chatBody("   ", "opus-4-8", null, null));
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // ----------------------------------------------------------------------- //
    // Conversation depth + model switching
    // ----------------------------------------------------------------------- //

    @Test
    void threeTurnConversationResendsFullHistory() {
        queueText("a1");
        queueText("a2");
        queueText("a3");

        String cid = json(postChat(chatBody("q1", "opus-4-8", null, null)))
                .get("conversationId").asText();
        postChat(chatBody("q2", "opus-4-8", null, cid));
        postChat(chatBody("q3", "opus-4-8", null, cid));

        assertThat(store.loadMessages(cid)).hasSize(6);
        assertThat(roles(gatewayCalls.get(2)))
                .containsExactly("user", "assistant", "user", "assistant", "user");
    }

    @Test
    void modelSwitchingMidConversationResendsFullHistory() {
        queueText("first");
        queueText("second");

        String cid = json(postChat(chatBody("q1", "opus-4-8", null, null)))
                .get("conversationId").asText();
        postChat(chatBody("q2", "haiku-4-5", null, cid));

        GatewayCall secondCall = gatewayCalls.get(1);
        assertThat(secondCall.modelId()).isEqualTo("claude-haiku-4-5");
        assertThat(secondCall.extraBody()).isEmpty();
        assertThat(roles(secondCall)).containsExactly("user", "assistant", "user");
    }

    // ----------------------------------------------------------------------- //
    // Security
    // ----------------------------------------------------------------------- //

    @Test
    void pathTraversalConversationIdIsRejected() {
        // Decoded this is "../../etc/passwd". Tomcat rejects the encoded slash
        // before routing (400); the store's basename guard would otherwise yield a
        // 404. Either way it is a client error and never serves a file outside the
        // store. (FastAPI returned 404; both are safe.)
        ResponseEntity<String> resp = rest.getForEntity(
                url("/api/conversations/..%2F..%2Fetc%2Fpasswd"), String.class);
        assertThat(resp.getStatusCode().is4xxClientError()).isTrue();
    }

    // ----------------------------------------------------------------------- //
    // Soft-delete / archive
    // ----------------------------------------------------------------------- //

    @Test
    void deleteConversationArchivesAndRemoves() throws IOException {
        queueText("an answer");
        String cid = json(postChat(chatBody("a question", "opus-4-8", null, null)))
                .get("conversationId").asText();
        String original = Files.readString(CONV_DIR.resolve(cid + ".jsonl"));

        ResponseEntity<String> resp = rest.exchange(
                url("/api/conversations/" + cid), HttpMethod.DELETE, null, String.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(resp).get("conversationId").asText()).isEqualTo(cid);
        // Original removed from the live store.
        assertThat(store.loadMessages(cid)).isEmpty();
        assertThat(Files.exists(CONV_DIR.resolve(cid + ".jsonl"))).isFalse();
        // Compressed copy round-trips to the original.
        Path gz = CONV_DIR.resolve("archive").resolve(cid + ".jsonl.gz");
        assertThat(Files.exists(gz)).isTrue();
        try (var in = new GZIPInputStream(Files.newInputStream(gz))) {
            assertThat(new String(in.readAllBytes(), UTF_8)).isEqualTo(original);
        }
        // No longer in the sidebar listing.
        assertThat(json(rest.getForEntity(url("/api/conversations"), String.class))).isEmpty();
    }

    @Test
    void deleteUnknownConversationReturns404() {
        ResponseEntity<String> resp = rest.exchange(
                url("/api/conversations/deadbeefdeadbeefdeadbeefdeadbeef"),
                HttpMethod.DELETE, null, String.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void deleteAllConversationsBundlesAndClears() throws IOException {
        queueText("a1");
        queueText("a2");
        String cid1 = json(postChat(chatBody("first", "opus-4-8", null, null)))
                .get("conversationId").asText();
        String cid2 = json(postChat(chatBody("second", "opus-4-8", null, null)))
                .get("conversationId").asText();

        ResponseEntity<String> resp = rest.exchange(
                url("/api/conversations"), HttpMethod.DELETE, null, String.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(resp).get("count").asInt()).isEqualTo(2);
        assertThat(json(rest.getForEntity(url("/api/conversations"), String.class))).isEmpty();
        try (var paths = Files.list(CONV_DIR)) {
            assertThat(paths.filter(p -> p.toString().endsWith(".jsonl")).toList()).isEmpty();
        }
        Path archiveDir = CONV_DIR.resolve("archive");
        List<Path> bundles;
        try (var paths = Files.list(archiveDir)) {
            bundles = paths.filter(p -> p.getFileName().toString().startsWith("all-")
                    && p.toString().endsWith(".zip")).toList();
        }
        assertThat(bundles).hasSize(1);
        try (ZipFile zf = new ZipFile(bundles.get(0).toFile())) {
            Set<String> names = zf.stream().map(ZipEntry::getName).collect(Collectors.toSet());
            assertThat(names).containsExactlyInAnyOrder(cid1 + ".jsonl", cid2 + ".jsonl");
        }
    }

    @Test
    void deleteAllWhenEmptyReturnsZero() {
        ResponseEntity<String> resp = rest.exchange(
                url("/api/conversations"), HttpMethod.DELETE, null, String.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(resp).get("count").asInt()).isEqualTo(0);
    }

    // ----------------------------------------------------------------------- //
    // Coach sessions
    // ----------------------------------------------------------------------- //

    static final String OPENING_INSTRUCTION = "Розпочни співбесіду — постав лише перше запитання.";

    private static Path cooDir() {
        return COACHES_DIR.resolve("Chief Operating Officer");
    }

    private static void writeCooPrompt(String name, String content) throws IOException {
        Files.createDirectories(cooDir());
        Files.writeString(cooDir().resolve(name), content);
    }

    /** A new-chat body with a coach selected — blank message, no conversationId. */
    private static Map<String, Object> coachBody(String coachType) {
        Map<String, Object> body = chatBody("", "opus-4-8", null, null);
        body.put("coachType", coachType);
        return body;
    }

    private static Path spanishDir() {
        return COACHES_DIR.resolve("Spanish");
    }

    private static void writeSpanishTopics(String... topics) throws IOException {
        var dir = spanishDir();
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("temas-b1.txt"), String.join("\n", topics), UTF_8);
    }

    private static void writeSpanishTopicsByLevel(List<String> b1, List<String> b2) throws IOException {
        var dir = spanishDir();
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("temas-b1.txt"), String.join("\n", b1), UTF_8);
        Files.writeString(dir.resolve("temas-b2.txt"), String.join("\n", b2), UTF_8);
    }

    /** New-Spanish-chat body; topic omitted when null. */
    private static Map<String, Object> spanishBody(String topic, String words) {
        Map<String, Object> body = chatBody(words != null ? words : "", "sonnet-4-6", null, null);
        body.put("coachType", "spanish");
        if (topic != null) body.put("topic", topic);
        return body;
    }

    private static Path claudeDir() {
        return COACHES_DIR.resolve("Claude");
    }

    private static void writeClaudePrompt(String name, String content) throws IOException {
        var dir = claudeDir();
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(name), content, UTF_8);
    }

    /** New-Claude-Architect-chat body; topic omitted when null. */
    private static Map<String, Object> claudeBody(String topic) {
        Map<String, Object> body = chatBody("", "sonnet-4-6", null, null);
        body.put("coachType", "claude-architect");
        if (topic != null) body.put("topic", topic);
        return body;
    }

    // ── Commit 1: Serve Claude Architect topics from coaches/Claude prompt files ── //

    @Test
    void claudeTopicsEndpointReturnsPromptFileStemsInOrder() throws IOException {
        writeClaudePrompt("2.1 Tool interface design.md", "content");
        writeClaudePrompt("1.1 Agentic loops.md", "content");
        writeClaudePrompt("README.md", "index");
        writeClaudePrompt("notes.txt", "ignored");

        var resp = rest.getForEntity(url("/api/coaches/claude-architect/topics"), String.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode body = json(resp);
        assertThat(body.isArray()).isTrue();
        assertThat(body).hasSize(2);
        assertThat(body.get(0).asText()).isEqualTo("1.1 Agentic loops");
        assertThat(body.get(1).asText()).isEqualTo("2.1 Tool interface design");
    }

    @Test
    void claudeTopicsEndpointWithMissingDirReturns500() {
        var resp = rest.getForEntity(url("/api/coaches/claude-architect/topics"), String.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(json(resp).get("message").asText()).contains("topics");
    }

    // ── Commit 2: Start Claude Architect quiz chats from a selected topic ─── //

    @Test
    void claudeChatStartsQuizWithPersonaAndTopicPrompt() throws IOException {
        writeClaudePrompt("1.1 Agentic loops.md", "STOP_REASON DRILL");

        var resp = postChat(claudeBody("1.1 Agentic loops"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        var call = gatewayCalls.get(gatewayCalls.size() - 1);
        assertThat(call.system()).contains("Claude Certified Architect");
        assertThat(call.system()).contains("MANDATORY format");
        assertThat(call.system()).contains("STOP_REASON DRILL");
        assertThat(roles(call)).containsExactly("user");
        assertThat(textOf(lastUserMessage())).isEqualTo("Ask me the first exam question.");

        var cid = json(resp).get("conversationId").asText();
        var history = rest.getForEntity(url("/api/conversations/" + cid), String.class);
        assertThat(json(history).get(0).get("content").asText()).isEqualTo("Ask me the first exam question.");
    }

    @Test
    void claudeChatPersistsPromptFileMetaSidecar() throws IOException {
        writeClaudePrompt("1.1 Agentic loops.md", "content");

        var resp = postChat(claudeBody("1.1 Agentic loops"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        var cid = json(resp).get("conversationId").asText();
        var meta = store.coachMeta(cid);
        assertThat(meta).isPresent();
        assertThat(meta.get().coachType().value()).isEqualTo("claude-architect");
        assertThat(meta.get().promptFile()).isEqualTo("1.1 Agentic loops.md");
        assertThat(meta.get().topic()).isNull();
    }

    @Test
    void claudeConversationListItemShowsTopicPreview() throws IOException {
        writeClaudePrompt("1.1 Agentic loops.md", "content");

        postChat(claudeBody("1.1 Agentic loops"));

        var list = rest.getForEntity(url("/api/conversations"), String.class);
        var item = json(list).get(0);
        assertThat(item.get("preview").asText()).isEqualTo("Claude · 1.1 Agentic loops");
        assertThat(item.get("coachType").asText()).isEqualTo("claude-architect");
    }

    @Test
    void claudeFollowUpIsPassthroughWithPersonaSystemPrompt() throws IOException {
        writeClaudePrompt("1.1 Agentic loops.md", "STOP_REASON DRILL");

        var startResp = json(postChat(claudeBody("1.1 Agentic loops")));
        var cid = startResp.get("conversationId").asText();

        var followUp = chatBody("Next question.", "sonnet-4-6", null, cid);
        postChat(followUp);

        var call = gatewayCalls.get(gatewayCalls.size() - 1);
        assertThat(call.system()).contains("Claude Certified Architect");
        assertThat(call.system()).contains("STOP_REASON DRILL");
        assertThat(roles(call)).containsExactly("user", "assistant", "user");
        assertThat(textOf(lastUserMessage())).isEqualTo("Next question.");
    }

    @Test
    void claudeChatWithoutTopicReturns400() throws IOException {
        writeClaudePrompt("1.1 Agentic loops.md", "content");

        var resp = postChat(claudeBody(null));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(resp).get("message").asText()).contains("topic");
        assertThat(CONV_DIR.toFile().list()).isEmpty();
        assertThat(gatewayCalls).isEmpty();
    }

    @Test
    void claudeChatWithUnknownTopicReturns400() throws IOException {
        writeClaudePrompt("1.1 Agentic loops.md", "content");

        var resp = postChat(claudeBody("No such topic"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(resp).get("message").asText()).contains("No such topic");
        assertThat(CONV_DIR.toFile().list()).isEmpty();
    }

    @Test
    void claudeChatWithNonBlankMessageReturns400() throws IOException {
        writeClaudePrompt("1.1 Agentic loops.md", "content");
        var body = claudeBody("1.1 Agentic loops");
        body.put("message", "hi");

        var resp = postChat(body);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(resp).get("message").asText()).contains("blank");
        assertThat(CONV_DIR.toFile().list()).isEmpty();
    }

    @Test
    void claudeChatOnExistingConversationReturns400() throws IOException {
        writeClaudePrompt("1.1 Agentic loops.md", "content");
        var body = claudeBody("1.1 Agentic loops");
        body.put("conversationId", "existing123");

        var resp = postChat(body);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(resp).get("message").asText()).contains("new chat");
    }

    @Test
    void claudeChatWithMissingPromptsDirReturns500() {
        var resp = postChat(claudeBody("1.1 Agentic loops"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(CONV_DIR.toFile().list()).isEmpty();
        assertThat(gatewayCalls).isEmpty();
    }

    // ── Java Interview Coach: topic-grid interview chats ─────────────────── //

    private static Path javaDir() {
        return COACHES_DIR.resolve("Java");
    }

    private static void writeJavaPrompt(String name, String content) throws IOException {
        var dir = javaDir();
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(name), content, UTF_8);
    }

    /** New-Java-chat body; topic omitted when null. */
    private static Map<String, Object> javaBody(String topic) {
        Map<String, Object> body = chatBody("", "sonnet-4-6", null, null);
        body.put("coachType", "java");
        if (topic != null) body.put("topic", topic);
        return body;
    }

    @Test
    void javaTopicsEndpointStripsNumericPrefixAndSortsByFile() throws IOException {
        writeJavaPrompt("02 Multithreading and Concurrency.md", "content");
        writeJavaPrompt("01 Java Core.md", "content");
        writeJavaPrompt("README.md", "index");

        var resp = rest.getForEntity(url("/api/coaches/java/topics"), String.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode body = json(resp);
        assertThat(body.isArray()).isTrue();
        assertThat(body).hasSize(2);
        assertThat(body.get(0).asText()).isEqualTo("Java Core");
        assertThat(body.get(1).asText()).isEqualTo("Multithreading and Concurrency");
    }

    @Test
    void javaTopicsEndpointWithMissingDirReturns500() {
        var resp = rest.getForEntity(url("/api/coaches/java/topics"), String.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(json(resp).get("message").asText()).contains("topics");
    }

    @Test
    void javaTopicFileMustStartWithTwoDigitsAndSpaceOrTopicsFail500() throws IOException {
        writeJavaPrompt("BadName.md", "content");

        var resp = rest.getForEntity(url("/api/coaches/java/topics"), String.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
    }

    @Test
    void javaChatStartsInterviewWithPersonaAndTopicPrompt() throws IOException {
        writeJavaPrompt("01 Java Core.md", "STRING_POOL_DRILL");

        var resp = postChat(javaBody("Java Core"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        var call = gatewayCalls.get(gatewayCalls.size() - 1);
        assertThat(call.system()).contains("interview");
        assertThat(call.system()).contains("STRING_POOL_DRILL");
        assertThat(roles(call)).containsExactly("user");
        assertThat(textOf(lastUserMessage())).isEqualTo("Ask me the first interview question.");

        var cid = json(resp).get("conversationId").asText();
        var history = rest.getForEntity(url("/api/conversations/" + cid), String.class);
        assertThat(json(history).get(0).get("content").asText()).isEqualTo("Ask me the first interview question.");
    }

    @Test
    void javaChatPersistsPromptFileMetaSidecar() throws IOException {
        writeJavaPrompt("01 Java Core.md", "content");

        var resp = postChat(javaBody("Java Core"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        var cid = json(resp).get("conversationId").asText();
        var meta = store.coachMeta(cid);
        assertThat(meta).isPresent();
        assertThat(meta.get().coachType().value()).isEqualTo("java");
        assertThat(meta.get().promptFile()).isEqualTo("01 Java Core.md");
        assertThat(meta.get().topic()).isNull();
    }

    @Test
    void javaConversationListItemShowsTopicPreview() throws IOException {
        writeJavaPrompt("01 Java Core.md", "content");

        postChat(javaBody("Java Core"));

        var list = rest.getForEntity(url("/api/conversations"), String.class);
        var item = json(list).get(0);
        assertThat(item.get("preview").asText()).isEqualTo("Java · Java Core");
        assertThat(item.get("coachType").asText()).isEqualTo("java");
    }

    @Test
    void javaFollowUpIsPassthroughWithPersonaSystemPrompt() throws IOException {
        writeJavaPrompt("01 Java Core.md", "STRING_POOL_DRILL");

        var startResp = json(postChat(javaBody("Java Core")));
        var cid = startResp.get("conversationId").asText();

        var followUp = chatBody("Next question.", "sonnet-4-6", null, cid);
        postChat(followUp);

        var call = gatewayCalls.get(gatewayCalls.size() - 1);
        assertThat(call.system()).contains("interview");
        assertThat(call.system()).contains("STRING_POOL_DRILL");
        assertThat(roles(call)).containsExactly("user", "assistant", "user");
        assertThat(textOf(lastUserMessage())).isEqualTo("Next question.");
    }

    @Test
    void javaChatWithoutTopicReturns400() throws IOException {
        writeJavaPrompt("01 Java Core.md", "content");

        var resp = postChat(javaBody(null));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(resp).get("message").asText()).contains("topic");
        assertThat(CONV_DIR.toFile().list()).isEmpty();
        assertThat(gatewayCalls).isEmpty();
    }

    @Test
    void javaChatWithUnknownTopicReturns400() throws IOException {
        writeJavaPrompt("01 Java Core.md", "content");

        var resp = postChat(javaBody("No such topic"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(resp).get("message").asText()).contains("No such topic");
        assertThat(CONV_DIR.toFile().list()).isEmpty();
    }

    @Test
    void javaChatWithNonBlankMessageReturns400() throws IOException {
        writeJavaPrompt("01 Java Core.md", "content");
        var body = javaBody("Java Core");
        body.put("message", "hi");

        var resp = postChat(body);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(resp).get("message").asText()).contains("blank");
        assertThat(CONV_DIR.toFile().list()).isEmpty();
    }

    @Test
    void javaChatOnExistingConversationReturns400() throws IOException {
        writeJavaPrompt("01 Java Core.md", "content");
        var body = javaBody("Java Core");
        body.put("conversationId", "existing123");

        var resp = postChat(body);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(resp).get("message").asText()).contains("new chat");
    }

    @Test
    void javaChatWithMissingPromptsDirReturns500() {
        var resp = postChat(javaBody("Java Core"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(CONV_DIR.toFile().list()).isEmpty();
        assertThat(gatewayCalls).isEmpty();
    }

    // ── System Design Interview Coach: case grid + Fundamentals drill ─────── //

    private static final String DRILL = "Fundamentals drill";

    private static Path systemDesignDir() {
        return COACHES_DIR.resolve("System Design");
    }

    private static void writeSystemDesign(String name, String content) throws IOException {
        var dir = systemDesignDir();
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(name), content, UTF_8);
    }

    /** Case 01 + 02 plus the two shared references every System Design prompt appends. */
    private static void writeSystemDesignSet() throws IOException {
        writeSystemDesign("01 Scale from zero to millions of users.md", "SCALE_CASE_BODY");
        writeSystemDesign("02 Rate limiter.md", "RATE_LIMITER_CASE_BODY");
        writeSystemDesign("00 Concepts.md", "CONCEPTS_BODY");
        writeSystemDesign("00 Numbers cheat sheet.md", "NUMBERS_BODY");
    }

    /** New-System-Design-chat body; topic omitted when null. */
    private static Map<String, Object> systemDesignBody(String topic) {
        Map<String, Object> body = chatBody("", "sonnet-4-6", null, null);
        body.put("coachType", "system-design");
        if (topic != null) body.put("topic", topic);
        return body;
    }

    @Test
    void systemDesignTopicsEndpointListsCasesSortedWithoutSharedFiles() throws IOException {
        writeSystemDesign("02 Rate limiter.md", "content");
        writeSystemDesign("01 Scale from zero to millions of users.md", "content");
        writeSystemDesign("00 Concepts.md", "shared");
        writeSystemDesign("00 Numbers cheat sheet.md", "shared");
        writeSystemDesign("README.md", "index");

        var resp = rest.getForEntity(url("/api/coaches/system-design/topics"), String.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode body = json(resp);
        assertThat(body).hasSize(2);
        assertThat(body.get(0).asText()).isEqualTo("Scale from zero to millions of users");
        assertThat(body.get(1).asText()).isEqualTo("Rate limiter");
    }

    @Test
    void systemDesignTopicsEndpointWithMissingDirReturns500() {
        var resp = rest.getForEntity(url("/api/coaches/system-design/topics"), String.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(json(resp).get("message").asText()).contains("topics");
    }

    @Test
    void systemDesignCaseStartsInterviewWithPersonaCaseAndSharedReferences() throws IOException {
        writeSystemDesignSet();

        var resp = postChat(systemDesignBody("Rate limiter"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        var call = gatewayCalls.get(gatewayCalls.size() - 1);
        assertThat(call.system()).containsSubsequence(
                "system design interviewer", "RATE_LIMITER_CASE_BODY", "CONCEPTS_BODY", "NUMBERS_BODY");
        assertThat(call.system()).doesNotContain("SCALE_CASE_BODY");
        assertThat(roles(call)).containsExactly("user");
        assertThat(textOf(lastUserMessage())).isEqualTo("Start the interview.");

        var cid = json(resp).get("conversationId").asText();
        var history = rest.getForEntity(url("/api/conversations/" + cid), String.class);
        assertThat(json(history).get(0).get("content").asText()).isEqualTo("Start the interview.");
    }

    @Test
    void systemDesignCasePersistsPromptFileMetaSidecar() throws IOException {
        writeSystemDesignSet();

        var resp = postChat(systemDesignBody("Rate limiter"));

        var meta = store.coachMeta(json(resp).get("conversationId").asText());
        assertThat(meta).isPresent();
        assertThat(meta.get().coachType().value()).isEqualTo("system-design");
        assertThat(meta.get().promptFile()).isEqualTo("02 Rate limiter.md");
        assertThat(meta.get().topic()).isNull();
    }

    @Test
    void systemDesignConversationListItemShowsCasePreview() throws IOException {
        writeSystemDesignSet();

        postChat(systemDesignBody("Rate limiter"));

        var item = json(rest.getForEntity(url("/api/conversations"), String.class)).get(0);
        assertThat(item.get("preview").asText()).isEqualTo("System Design · Rate limiter");
        assertThat(item.get("coachType").asText()).isEqualTo("system-design");
    }

    @Test
    void systemDesignDrillUsesDrillPersonaAndSharedReferencesWithoutACase() throws IOException {
        writeSystemDesignSet();

        var resp = postChat(systemDesignBody(DRILL));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        var call = gatewayCalls.get(gatewayCalls.size() - 1);
        assertThat(call.system()).containsSubsequence("rapid-fire", "CONCEPTS_BODY", "NUMBERS_BODY");
        assertThat(call.system()).doesNotContain("system design interviewer");
        assertThat(call.system()).doesNotContain("SCALE_CASE_BODY").doesNotContain("RATE_LIMITER_CASE_BODY");
        assertThat(call.system()).contains("Give me a hint.", "Reveal the answer.", "Next question.");
        assertThat(textOf(lastUserMessage())).isEqualTo("Ask me the first drill question.");
    }

    @Test
    void systemDesignDrillPersistsTopicOnlyMetaAndShowsPreview() throws IOException {
        writeSystemDesignSet();

        var resp = postChat(systemDesignBody(DRILL));

        var cid = json(resp).get("conversationId").asText();
        var meta = store.coachMeta(cid);
        assertThat(meta).isPresent();
        assertThat(meta.get().coachType().value()).isEqualTo("system-design");
        assertThat(meta.get().promptFile()).isNull();
        assertThat(meta.get().topic()).isEqualTo(DRILL);
        var item = json(rest.getForEntity(url("/api/conversations"), String.class)).get(0);
        assertThat(item.get("preview").asText()).isEqualTo("System Design · Fundamentals drill");
    }

    @Test
    void systemDesignDrillFollowUpResendsSameSystemPrompt() throws IOException {
        writeSystemDesignSet();
        var cid = json(postChat(systemDesignBody(DRILL))).get("conversationId").asText();
        var first = lastSystem();

        postChat(chatBody("Next question.", "sonnet-4-6", null, cid));

        assertThat(lastSystem()).isEqualTo(first);
        assertThat(roles(gatewayCalls.get(gatewayCalls.size() - 1))).containsExactly("user", "assistant", "user");
    }

    @Test
    void systemDesignFollowUpResendsSameSystemPromptAndAcceptsSketchImage() throws IOException {
        writeSystemDesignSet();
        var cid = json(postChat(systemDesignBody("Rate limiter"))).get("conversationId").asText();
        var first = lastSystem();
        byte[] png = {(byte) 0x89, 'P', 'N', 'G', 0, 0, 0, 1};

        var resp = postChatMultipart(chatBody("Here is my sketch.", "sonnet-4-6", null, cid),
                List.of(new PartFile("sketch.png", "image/png", png)));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(lastSystem()).isEqualTo(first);
        assertThat(uploads).singleElement().satisfies(u -> assertThat(u.filename()).isEqualTo("sketch.png"));
        assertThat(lastUserMessage().content()).containsExactly(
                new TextBlock("Here is my sketch."),
                new AttachmentBlock("file_test_0001", IMAGE_PNG, "sketch.png", AttachmentBlock.Kind.IMAGE));
    }

    @Test
    void systemDesignChatWithoutTopicReturns400() throws IOException {
        writeSystemDesignSet();

        var resp = postChat(systemDesignBody(null));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(resp).get("message").asText()).contains("topic");
        assertThat(CONV_DIR.toFile().list()).isEmpty();
        assertThat(gatewayCalls).isEmpty();
    }

    @Test
    void systemDesignChatWithUnknownTopicReturns400() throws IOException {
        writeSystemDesignSet();

        var resp = postChat(systemDesignBody("No such case"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(resp).get("message").asText()).contains("No such case");
        assertThat(CONV_DIR.toFile().list()).isEmpty();
    }

    @Test
    void systemDesignChatWithSharedReferenceAsTopicReturns400() throws IOException {
        writeSystemDesignSet();

        var resp = postChat(systemDesignBody("Concepts"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(CONV_DIR.toFile().list()).isEmpty();
    }

    @Test
    void systemDesignChatWithNonBlankMessageReturns400() throws IOException {
        writeSystemDesignSet();
        var body = systemDesignBody("Rate limiter");
        body.put("message", "hi");

        var resp = postChat(body);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(resp).get("message").asText()).contains("blank");
        assertThat(CONV_DIR.toFile().list()).isEmpty();
    }

    @Test
    void systemDesignChatStartWithFilesReturns400() throws IOException {
        writeSystemDesignSet();

        var resp = postChatMultipart(systemDesignBody("Rate limiter"),
                List.of(new PartFile("sketch.png", "image/png", new byte[]{1})));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(resp).get("message").asText()).contains("files");
        assertThat(CONV_DIR.toFile().list()).isEmpty();
        assertThat(uploads).isEmpty();
    }

    @Test
    void systemDesignChatOnExistingConversationReturns400() throws IOException {
        writeSystemDesignSet();
        var body = systemDesignBody("Rate limiter");
        body.put("conversationId", "existing123");

        var resp = postChat(body);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(resp).get("message").asText()).contains("new chat");
    }

    @Test
    void systemDesignChatWithMissingSharedReferenceReturns500AndPersistsNothing() throws IOException {
        writeSystemDesign("02 Rate limiter.md", "RATE_LIMITER_CASE_BODY");

        var resp = postChat(systemDesignBody("Rate limiter"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(CONV_DIR.toFile().list()).isEmpty();
        assertThat(gatewayCalls).isEmpty();
    }

    // ── Direct each new quiz's first question at a random topic bullet ── //

    private static final List<String> QUIZ_BULLETS = List.of(
            "MCP server scoping: project-level vs user-level.",
            "Environment variable expansion in .mcp.json for credential management.",
            "Simultaneous tool discovery at connection time.",
            "Configuring shared MCP servers with token expansion.",
            "Exposing content catalogs as MCP resources.");

    /** A topic blueprint whose only {@code - } lines are the five known bullets. */
    private static final String BULLETED_BLUEPRINT = """
            # 2.4 MCP server integration

            Test knowledge of:
            - MCP server scoping: project-level vs user-level.
            - Environment variable expansion in .mcp.json for credential management.
            - Simultaneous tool discovery at connection time.

            Test skills in:
            - Configuring shared MCP servers with token expansion.
            - Exposing content catalogs as MCP resources.
            """;

    @Test
    void claudeChatOpeningTurnTargetsOneTopicBullet() throws IOException {
        writeClaudePrompt("2.4 MCP server integration.md", BULLETED_BLUEPRINT);

        var resp = postChat(claudeBody("2.4 MCP server integration"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        var opening = textOf(lastUserMessage());
        assertThat(opening).startsWith("Ask me the first exam question.");
        assertThat(QUIZ_BULLETS).filteredOn(opening::endsWith).hasSize(1);

        var cid = json(resp).get("conversationId").asText();
        var history = rest.getForEntity(url("/api/conversations/" + cid), String.class);
        assertThat(json(history).get(0).get("content").asText()).isEqualTo(opening);
    }

    @Test
    void claudeChatOpeningBulletVariesAcrossChats() throws IOException {
        writeClaudePrompt("2.4 MCP server integration.md", BULLETED_BLUEPRINT);

        var seen = new HashSet<String>();
        for (int i = 0; i < 25; i++) {
            postChat(claudeBody("2.4 MCP server integration"));
            var opening = textOf(lastUserMessage());
            QUIZ_BULLETS.stream().filter(opening::endsWith).forEach(seen::add);
        }

        // 25 draws over 5 bullets land on a single one with probability 5^-24.
        assertThat(seen).hasSizeGreaterThan(1);
    }

    // ── Ground Claude Architect questions in official docs (front-matter sources) ── //

    private static final String DOC_URL_TOOLS =
            "https://platform.claude.com/docs/en/agents-and-tools/tool-use/overview.md";
    private static final String DOC_URL_STOP =
            "https://platform.claude.com/docs/en/api/handling-stop-reasons.md";

    /** A topic blueprint declaring two official-doc sources in its front-matter. */
    private static final String SOURCED_BLUEPRINT = """
            <!-- sources:
            %s
            %s
            -->
            STOP_REASON DRILL""".formatted(DOC_URL_TOOLS, DOC_URL_STOP);

    /** Script the docs fetch to return a distinct body per URL, recording each call. */
    private void scriptDocFetch() {
        doAnswer(inv -> {
            URI url = inv.getArgument(0);
            docFetches.add(url);
            return url.toString().contains("stop-reasons")
                    ? "STOP REASONS DOC BODY" : "TOOL USE DOC BODY";
        }).when(docFetchGateway).fetch(any());
    }

    /** Push every doc snapshot's mtime {@code age} into the past. */
    private static void ageSnapshots(Duration age) throws IOException {
        var past = FileTime.from(Instant.now().minus(age));
        try (var snapshots = Files.list(claudeDir().resolve("docs"))) {
            for (Path snapshot : snapshots.toList())
                Files.setLastModifiedTime(snapshot, past);
        }
    }

    private String lastSystem() {
        return gatewayCalls.get(gatewayCalls.size() - 1).system();
    }

    @Test
    void claudeChatStuffsOfficialDocsIntoSystemPrompt() throws IOException {
        writeClaudePrompt("1.1 Agentic loops.md", SOURCED_BLUEPRINT);
        scriptDocFetch();

        var resp = postChat(claudeBody("1.1 Agentic loops"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(lastSystem()).containsSubsequence(
                "Claude Certified Architect",
                "STOP_REASON DRILL",
                "=== OFFICIAL DOCUMENTATION (source of truth): " + DOC_URL_TOOLS + " ===",
                "TOOL USE DOC BODY",
                "=== OFFICIAL DOCUMENTATION (source of truth): " + DOC_URL_STOP + " ===",
                "STOP REASONS DOC BODY");
        assertThat(lastSystem()).doesNotContain("<!-- sources:");
    }

    @Test
    void claudeChatWithoutSourcesLeavesSystemPromptAsBefore() throws IOException {
        writeClaudePrompt("1.1 Agentic loops.md", "STOP_REASON DRILL");

        postChat(claudeBody("1.1 Agentic loops"));

        assertThat(lastSystem()).endsWith("STOP_REASON DRILL");
        assertThat(lastSystem()).doesNotContain("OFFICIAL DOCUMENTATION");
        verifyNoInteractions(docFetchGateway);
    }

    @Test
    void claudeChatSurvivesDocFetchFailure() throws IOException {
        writeClaudePrompt("1.1 Agentic loops.md", SOURCED_BLUEPRINT);
        doThrow(new RuntimeException("docs down")).when(docFetchGateway).fetch(any());

        var resp = postChat(claudeBody("1.1 Agentic loops"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(lastSystem()).contains("STOP_REASON DRILL");
        assertThat(lastSystem()).doesNotContain("OFFICIAL DOCUMENTATION");
        assertThat(lastSystem()).doesNotContain("<!-- sources:");
    }

    @Test
    void claudeFollowUpResendsSameDocs() throws IOException {
        writeClaudePrompt("1.1 Agentic loops.md", SOURCED_BLUEPRINT);
        scriptDocFetch();

        var cid = json(postChat(claudeBody("1.1 Agentic loops"))).get("conversationId").asText();
        postChat(chatBody("Next question.", "sonnet-4-6", null, cid));

        var first = gatewayCalls.get(gatewayCalls.size() - 2).system();
        assertThat(first).contains("TOOL USE DOC BODY");
        assertThat(lastSystem()).isEqualTo(first);
    }

    @Test
    void claudeSecondConversationReusesDocSnapshots() throws IOException {
        writeClaudePrompt("1.1 Agentic loops.md", SOURCED_BLUEPRINT);
        scriptDocFetch();

        postChat(claudeBody("1.1 Agentic loops"));
        postChat(claudeBody("1.1 Agentic loops"));

        assertThat(docFetches).hasSize(2); // one per URL, not per conversation
        assertThat(lastSystem()).contains("TOOL USE DOC BODY");
        try (var snapshots = Files.list(claudeDir().resolve("docs"))) {
            assertThat(snapshots.count()).isEqualTo(2);
        }
    }

    @Test
    void claudeExpiredSnapshotIsRefetched() throws IOException {
        writeClaudePrompt("1.1 Agentic loops.md", SOURCED_BLUEPRINT);
        scriptDocFetch();
        postChat(claudeBody("1.1 Agentic loops"));

        ageSnapshots(Duration.ofHours(25)); // past the 24h TTL
        postChat(claudeBody("1.1 Agentic loops"));

        assertThat(docFetches).hasSize(4);
        assertThat(lastSystem()).contains("TOOL USE DOC BODY");
    }

    @Test
    void claudeStaleSnapshotServesWhenDocFetchFails() throws IOException {
        writeClaudePrompt("1.1 Agentic loops.md", SOURCED_BLUEPRINT);
        scriptDocFetch();
        postChat(claudeBody("1.1 Agentic loops"));

        ageSnapshots(Duration.ofHours(25));
        doThrow(new RuntimeException("docs down")).when(docFetchGateway).fetch(any());
        var resp = postChat(claudeBody("1.1 Agentic loops"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(lastSystem()).contains("TOOL USE DOC BODY");
        assertThat(lastSystem()).contains("STOP REASONS DOC BODY");
    }

    @Test
    void claudeChatTruncatesOversizedDocs() throws IOException {
        writeClaudePrompt("1.1 Agentic loops.md", """
                <!-- sources:
                %s
                -->
                STOP_REASON DRILL""".formatted(DOC_URL_TOOLS));
        doAnswer(inv -> "X".repeat(50_000)).when(docFetchGateway).fetch(any());

        postChat(claudeBody("1.1 Agentic loops"));

        assertThat(lastSystem()).contains("[truncated]");
        assertThat(lastSystem().length()).isLessThan(20_000);
    }

    @Test
    void spanishTopicsEndpointReturnsSectionsByLevelInFileOrder() throws IOException {
        writeSpanishTopicsByLevel(
                List.of("Ser y estar", "", "  Por y para  "),
                List.of("Voz pasiva", "  ", "Estilo indirecto"));

        ResponseEntity<String> resp = rest.getForEntity(url("/api/coaches/spanish/topics"), String.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode body = json(resp);
        assertThat(body.isArray()).isTrue();
        assertThat(body).hasSize(2);
        assertThat(body.get(0).get("level").asText()).isEqualTo("B1");
        assertThat(body.get(0).get("topics")).hasSize(2);
        assertThat(body.get(0).get("topics").get(0).asText()).isEqualTo("Ser y estar");
        assertThat(body.get(0).get("topics").get(1).asText()).isEqualTo("Por y para");
        assertThat(body.get(1).get("level").asText()).isEqualTo("B2");
        assertThat(body.get(1).get("topics")).hasSize(2);
        assertThat(body.get(1).get("topics").get(0).asText()).isEqualTo("Voz pasiva");
        assertThat(body.get(1).get("topics").get(1).asText()).isEqualTo("Estilo indirecto");
    }

    @Test
    void spanishTopicsEndpointWithMissingFileReturns500() {
        // No temas.txt written — spanishDir may not even exist.
        ResponseEntity<String> resp = rest.getForEntity(url("/api/coaches/spanish/topics"), String.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(json(resp).get("message").asText()).contains("topics");
    }

    // ── Commit 2: Spanish chat with topic and composed practice prompt ─────── //

    @Test
    void spanishChatComposesPracticePromptFromTopicAndWords() throws IOException {
        writeSpanishTopics("Ser y estar");
        queueText("(caber) Only this matches.");

        var resp = postChat(spanishBody("Ser y estar", "caber, cavar pala"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        String cid = json(resp).get("conversationId").asText();

        GatewayCall call = gatewayCalls.get(gatewayCalls.size() - 1);
        assertThat(call.system()).contains("tutor de español").contains("entre paréntesis").contains("Ser y estar");
        assertThat(roles(call)).containsExactly("user");
        String userText = textOf(call.messages().get(0));
        assertThat(userText).contains("Quiero practicar «Ser y estar»");
        assertThat(userText).contains("caber, cavar pala");
        assertThat(userText).contains("una oración en inglés por cada palabra o expresión");
        assertThat(userText).contains("Baraja el orden");
        assertThat(userText).doesNotContain("oraciones en inglés"); // no backend-computed count

        JsonNode messages = json(rest.getForEntity(url("/api/conversations/" + cid), String.class));
        String persisted = messages.get(0).get("content").asText();
        assertThat(persisted).contains("Quiero practicar «Ser y estar»");
        assertThat(persisted).contains("caber, cavar pala");
        assertThat(persisted).contains("una oración en inglés por cada palabra o expresión");
    }

    @Test
    void spanishChatWithAttachmentOnlyReferencesAttachedFile() throws IOException {
        writeSpanishTopics("Ser y estar");
        queueText("(caber) Only this matches.");

        var req = spanishBody("Ser y estar", null);
        var resp = postChatMultipart(req, List.of(
                new PartFile("words.txt", "text/plain", "caber\ncavar".getBytes(UTF_8))));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        GatewayCall call = gatewayCalls.get(gatewayCalls.size() - 1);
        String userText = textOf(call.messages().get(0));
        assertThat(userText).contains("las palabras del archivo adjunto");
        assertThat(userText).contains("una oración en inglés por cada palabra");
        assertThat(call.messages().get(0).content()).hasSize(2); // TextBlock + AttachmentBlock
    }

    @Test
    void spanishChatWithWordsAndAttachmentPrefersTypedWords() throws IOException {
        writeSpanishTopics("Ser y estar");
        queueText("(caber) Only this matches.");

        var req = spanishBody("Ser y estar", "caber");
        var resp = postChatMultipart(req, List.of(
                new PartFile("words.txt", "text/plain", "other\nwords".getBytes(UTF_8))));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        GatewayCall call = gatewayCalls.get(gatewayCalls.size() - 1);
        String userText = textOf(call.messages().get(0));
        assertThat(userText).contains("las siguientes palabras:").contains("caber");
        assertThat(userText).contains("una oración en inglés por cada palabra o expresión");
        assertThat(call.messages().get(0).content()).hasSize(2); // attachment still sent
    }

    @Test
    void spanishChatPersistsTopicMetaSidecar() throws IOException {
        writeSpanishTopics("Ser y estar");
        queueText("(caber) Only this matches.");

        String cid = json(postChat(spanishBody("Ser y estar", "caber"))).get("conversationId").asText();

        JsonNode meta = mapper.readTree(Files.readString(CONV_DIR.resolve(cid + ".meta.json")));
        assertThat(meta.get("coachType").asText()).isEqualTo("spanish");
        assertThat(meta.get("topic").asText()).isEqualTo("Ser y estar");
        assertThat(meta.has("promptFile")).isFalse();
    }

    @Test
    void spanishConversationListItemShowsTopicPreview() throws IOException {
        writeSpanishTopics("Ser y estar");
        queueText("(caber) Only this matches.");

        postChat(spanishBody("Ser y estar", "caber"));

        JsonNode items = json(rest.getForEntity(url("/api/conversations"), String.class));
        assertThat(items.get(0).get("preview").asText()).isEqualTo("🇪🇸 Español · Ser y estar");
        assertThat(items.get(0).get("coachType").asText()).isEqualTo("spanish");
    }

    @Test
    void topiclessSpanishConversationShowsVocabularioPreview() throws IOException {
        // A 字 word-list seeded 語 session has no topic — the sidebar must still read meaningfully.
        queueText("(cráneo) Use this skull.\n(pala) The shovel is big.");

        postChat(spanishBody(null, "cráneo, pala"));

        JsonNode items = json(rest.getForEntity(url("/api/conversations"), String.class));
        assertThat(items.get(0).get("preview").asText()).isEqualTo("🇪🇸 Español · Vocabulario");
        assertThat(items.get(0).get("coachType").asText()).isEqualTo("spanish");
    }

    @Test
    void spanishFollowUpIsPassthroughWithPersonaSystemPrompt() throws IOException {
        writeSpanishTopics("Ser y estar");
        queueText("(caber) Only this matches.");
        String cid = json(postChat(spanishBody("Ser y estar", "caber"))).get("conversationId").asText();

        queueText("Muy bien.");
        Map<String, Object> followUp = chatBody("Mi traducción.", "sonnet-4-6", null, cid);
        postChat(followUp);

        GatewayCall call = gatewayCalls.get(gatewayCalls.size() - 1);
        assertThat(call.system()).contains("tutor de español");
        assertThat(roles(call)).containsExactly("user", "assistant", "user");
        assertThat(textOf(call.messages().get(2))).isEqualTo("Mi traducción.");
    }

    @Test
    void spanishChatWithoutTopicReturns400() throws IOException {
        // Topic-less Spanish chat is now valid — used for 字 word-list seeding into a 語 session.
        queueText("(caber) I'm surprised.\n(pala) The shovel.");

        var body = spanishBody(null, "caber, pala");
        var resp = postChat(body);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(resp).get("conversationId").asText()).isNotBlank();
        assertThat(gatewayCalls).hasSize(1);
    }

    @Test
    void spanishChatWithUnknownTopicReturns400() throws IOException {
        writeSpanishTopics("Ser y estar");

        var resp = postChat(spanishBody("No existe", "caber"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(resp).get("message").asText()).contains("No existe");
        try (var paths = Files.list(CONV_DIR)) {
            assertThat(paths.toList()).isEmpty();
        }
        assertThat(gatewayCalls).isEmpty();
    }

    @Test
    void spanishChatWithBlankMessageAndNoFilesReturns400() throws IOException {
        writeSpanishTopics("Ser y estar");

        var resp = postChat(spanishBody("Ser y estar", null));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        try (var paths = Files.list(CONV_DIR)) {
            assertThat(paths.toList()).isEmpty();
        }
        assertThat(gatewayCalls).isEmpty();
    }

    @Test
    void spanishChatOnExistingConversationReturns400() throws IOException {
        writeSpanishTopics("Ser y estar");
        queueText("ok");
        String cid = json(postChat(chatBody("hello", "sonnet-4-6", null, null))).get("conversationId").asText();

        var body = spanishBody("Ser y estar", "caber");
        body.put("conversationId", cid);
        var resp = postChat(body);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(resp).get("message").asText()).contains("new chat");
    }

    @Test
    void topicOnNonSpanishChatReturns400() throws IOException {
        var plain = chatBody("hello", "sonnet-4-6", null, null);
        plain.put("topic", "Ser y estar");
        assertThat(postChat(plain).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);

        writeSpanishTopics("Ser y estar");
        writeCooPrompt("01-prd.md", "SCENARIO");
        var coo = coachBody("chief-operating-officer");
        coo.put("topic", "Ser y estar");
        assertThat(postChat(coo).getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    @Test
    void spanishChatWithMissingTopicsFileReturns500() {
        var resp = postChat(spanishBody("Ser y estar", "caber"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(gatewayCalls).isEmpty();
    }

    // ── Commit 3: Parse Spanish tutor sentence lists ───────────────────────── //

    @Test
    void spanishChatResponseParsesSentencesFromAssistantReply() throws IOException {
        writeSpanishTopics("Ser y estar");
        // blank line between, caber repeated, multi-word hint
        String reply = "(caber) I'm surprised that the shovel hasn't fit in the car.\n"
                + "\n"
                + "(caber) He doubted that it would fit.\n"
                + "(cavar, pala) It's a shame that they haven't finished digging the hole yet.";
        queueText(reply);

        JsonNode resp = json(postChat(spanishBody("Ser y estar", "caber, caber, cavar")));

        assertThat(resp.get("sentences").isArray()).isTrue();
        assertThat(resp.get("sentences")).hasSize(3);
        assertThat(resp.get("sentences").get(0).get("hint").asText()).isEqualTo("caber");
        assertThat(resp.get("sentences").get(0).get("sentence").asText())
                .isEqualTo("I'm surprised that the shovel hasn't fit in the car.");
        assertThat(resp.get("sentences").get(1).get("hint").asText()).isEqualTo("caber");
        assertThat(resp.get("sentences").get(2).get("hint").asText()).isEqualTo("cavar, pala");
        assertThat(resp.get("sentences").get(2).get("sentence").asText())
                .isEqualTo("It's a shame that they haven't finished digging the hole yet.");
    }

    @Test
    void spanishFollowUpResponseParsesSentencesToo() throws IOException {
        writeSpanishTopics("Ser y estar");
        queueText("(caber) First sentence.");
        String cid = json(postChat(spanishBody("Ser y estar", "caber"))).get("conversationId").asText();

        queueText("(volver) She has become nervous.");
        JsonNode resp = json(postChat(chatBody("Mi traducción.", "sonnet-4-6", null, cid)));

        assertThat(resp.get("sentences")).isNotNull();
        assertThat(resp.get("sentences")).hasSize(1);
        assertThat(resp.get("sentences").get(0).get("hint").asText()).isEqualTo("volver");
    }

    @Test
    void spanishMixedContentReplyHasNullSentences() throws IOException {
        writeSpanishTopics("Ser y estar");
        queueText("¡Muy bien!\n(caber) Only this matches.");

        JsonNode resp = json(postChat(spanishBody("Ser y estar", "caber")));

        assertThat(resp.get("sentences").isNull()).isTrue();
    }

    @Test
    void plainChatResponseHasNullSentencesEvenWhenReplyMatchesFormat() {
        queueText("(caber) I'm surprised that the shovel hasn't fit in the car.");

        JsonNode resp = json(postChat(chatBody("hello", "sonnet-4-6", null, null)));

        assertThat(resp.get("sentences").isNull()).isTrue();
    }

    @Test
    void getSpanishConversationDerivesSentencesForAssistantMessages() throws IOException {
        writeSpanishTopics("Ser y estar");
        String reply = "(caber) I'm surprised.\n(pala) It's a shame.";
        queueText(reply);
        String cid = json(postChat(spanishBody("Ser y estar", "caber, pala"))).get("conversationId").asText();

        JsonNode messages = json(rest.getForEntity(url("/api/conversations/" + cid), String.class));

        // user message: no sentences
        assertThat(messages.get(0).get("sentences").isNull()).isTrue();
        // assistant message: parsed
        assertThat(messages.get(1).get("sentences").isArray()).isTrue();
        assertThat(messages.get(1).get("sentences")).hasSize(2);

        // raw JSONL must not contain "sentences" key
        String jsonl = Files.readString(CONV_DIR.resolve(cid + ".jsonl"));
        assertThat(jsonl).doesNotContain("\"sentences\"");
    }

    @Test
    void getCooConversationHasNullSentences() throws IOException {
        writeCooPrompt("01-prd.md", "SCENARIO");
        String reply = "(caber) I'm surprised that the shovel hasn't fit in the car.";
        queueText(reply);
        String cid = json(postChat(coachBody("chief-operating-officer"))).get("conversationId").asText();

        JsonNode messages = json(rest.getForEntity(url("/api/conversations/" + cid), String.class));

        messages.forEach(m -> assertThat(m.get("sentences").isNull()).isTrue());
    }

    // ── T17: 語 verdict block — grading reaches noam, never the browser ────── //

    @Test
    void spanishSystemPromptAsksForVerdictsWhenNoamAvailable() throws IOException {
        writeSpanishTopics("Ser y estar");
        when(noamGateway.isAvailable(any(), any())).thenReturn(true);
        queueText("(caber) Only this matches.");

        postChat(spanishBody("Ser y estar", "caber"));

        GatewayCall call = gatewayCalls.get(gatewayCalls.size() - 1);
        assertThat(call.system()).contains("===EVALUACIÓN===");
    }

    @Test
    void spanishSystemPromptOmitsVerdictsWhenNoamUnavailable() throws IOException {
        writeSpanishTopics("Ser y estar");
        // Default mock: isAvailable() is false.
        queueText("(caber) Only this matches.");

        postChat(spanishBody("Ser y estar", "caber"));

        GatewayCall call = gatewayCalls.get(gatewayCalls.size() - 1);
        assertThat(call.system()).doesNotContain("===EVALUACIÓN===");
    }

    @Test
    void spanishVerdictBlockIsStrippedFromAnswer() throws IOException {
        writeSpanishTopics("Ser y estar");
        when(noamGateway.isAvailable(any(), any())).thenReturn(true);
        queueText("(caber) Only this matches.");
        String cid = json(postChat(spanishBody("Ser y estar", "caber"))).get("conversationId").asText();

        when(noamGateway.createLexemes(any(), any())).thenReturn(List.of("lex-1"));
        queueText("¡Muy bien! Usaste \"cabe\" correctamente.\n\n===EVALUACIÓN===\n(caber) CORRECTO");
        JsonNode resp = json(postChat(chatBody("Mi traducción.", "sonnet-4-6", null, cid)));

        assertThat(resp.get("answer").asText()).doesNotContain("===EVALUACIÓN===");
        assertThat(resp.get("answer").asText()).contains("¡Muy bien!");
    }

    @Test
    void spanishVerdictBlockIsNotPersisted() throws IOException {
        writeSpanishTopics("Ser y estar");
        when(noamGateway.isAvailable(any(), any())).thenReturn(true);
        queueText("(caber) Only this matches.");
        String cid = json(postChat(spanishBody("Ser y estar", "caber"))).get("conversationId").asText();

        when(noamGateway.createLexemes(any(), any())).thenReturn(List.of("lex-1"));
        String stray = "¡Muy bien!\n\n===EVALUACIÓN===\n(caber) CORRECTO";
        queueText(stray);
        postChat(chatBody("Mi traducción.", "sonnet-4-6", null, cid));

        JsonNode messages = json(rest.getForEntity(url("/api/conversations/" + cid), String.class));
        String persisted = messages.get(3).get("content").asText();
        assertThat(persisted).doesNotContain("===EVALUACIÓN===");
        assertThat(persisted).contains("¡Muy bien!");

        String jsonl = Files.readString(CONV_DIR.resolve(cid + ".jsonl"));
        assertThat(jsonl).doesNotContain("EVALUACIÓN");
    }

    @Test
    void spanishVerdictsReportReviewsPerWord() throws IOException {
        writeSpanishTopics("Ser y estar");
        when(noamGateway.isAvailable(any(), any())).thenReturn(true);
        queueText("(caber) s1\n(cavar) s2\n(pala) s3");
        String cid = json(postChat(spanishBody("Ser y estar", "caber, cavar, pala")))
                .get("conversationId").asText();

        when(noamGateway.createLexemes(any(), any())).thenReturn(List.of("lex-caber", "lex-cavar", "lex-pala"));
        queueText("Corrección.\n\n===EVALUACIÓN===\n(caber) CORRECTO\n(cavar) PARCIAL\n(pala) INCORRECTO");
        postChat(chatBody("Mis traducciones.", "sonnet-4-6", null, cid));

        verify(noamGateway).createLexemes(SPANISH, List.of(
                new LexemeDraft("caber", null),
                new LexemeDraft("cavar", null),
                new LexemeDraft("pala", null)));
        verify(noamGateway).recordReview(eq(LEGACY), eq(SPANISH), eq("lex-caber"), eq("GOOD"));
        verify(noamGateway).recordReview(eq(LEGACY), eq(SPANISH), eq("lex-cavar"), eq("HARD"));
        verify(noamGateway).recordReview(eq(LEGACY), eq(SPANISH), eq("lex-pala"), eq("AGAIN"));
    }

    @Test
    void spanishVerdictsLogReportedReviews(CapturedOutput output) throws IOException {
        writeSpanishTopics("Ser y estar");
        when(noamGateway.isAvailable(any(), any())).thenReturn(true);
        queueText("(caber) s1\n(cavar) s2");
        String cid = json(postChat(spanishBody("Ser y estar", "caber, cavar")))
                .get("conversationId").asText();

        when(noamGateway.createLexemes(any(), any())).thenReturn(List.of("lex-caber", "lex-cavar"));
        queueText("Corrección.\n\n===EVALUACIÓN===\n(caber) CORRECTO\n(cavar) PARCIAL");
        postChat(chatBody("Mis traducciones.", "sonnet-4-6", null, cid));

        assertThat(output).contains("Reported 2 語 review(s) to noam (Legacy caller): caber=GOOD, cavar=HARD");
    }

    @Test
    void spanishTurnLogsWhenNoamUnavailable(CapturedOutput output) throws IOException {
        writeSpanishTopics("Ser y estar");
        // Default mock: isAvailable() is false.
        queueText("(caber) Only this matches.");

        postChat(spanishBody("Ser y estar", "caber"));

        assertThat(output).contains("noam unavailable; 語 verdicts off for this turn");
    }

    @Test
    void spanishMultiWordHintReportsEachWord() throws IOException {
        writeSpanishTopics("Ser y estar");
        when(noamGateway.isAvailable(any(), any())).thenReturn(true);
        queueText("(cavar, pala) s1");
        String cid = json(postChat(spanishBody("Ser y estar", "cavar, pala"))).get("conversationId").asText();

        when(noamGateway.createLexemes(any(), any())).thenReturn(List.of("lex-cavar", "lex-pala"));
        queueText("Corrección.\n\n===EVALUACIÓN===\n(cavar, pala) INCORRECTO");
        postChat(chatBody("Mi traducción.", "sonnet-4-6", null, cid));

        verify(noamGateway).createLexemes(SPANISH, List.of(
                new LexemeDraft("cavar", null),
                new LexemeDraft("pala", null)));
        verify(noamGateway).recordReview(eq(LEGACY), eq(SPANISH), eq("lex-cavar"), eq("AGAIN"));
        verify(noamGateway).recordReview(eq(LEGACY), eq(SPANISH), eq("lex-pala"), eq("AGAIN"));
    }

    @Test
    void spanishRepeatedWordReportsWorstGradeOnce() throws IOException {
        writeSpanishTopics("Ser y estar");
        when(noamGateway.isAvailable(any(), any())).thenReturn(true);
        queueText("(caber) s1\n(caber) s2");
        String cid = json(postChat(spanishBody("Ser y estar", "caber, caber"))).get("conversationId").asText();

        when(noamGateway.createLexemes(any(), any())).thenReturn(List.of("lex-caber"));
        queueText("Corrección.\n\n===EVALUACIÓN===\n(caber) CORRECTO\n(caber) INCORRECTO");
        postChat(chatBody("Mis traducciones.", "sonnet-4-6", null, cid));

        verify(noamGateway).createLexemes(SPANISH, List.of(new LexemeDraft("caber", null)));
        verify(noamGateway, times(1)).recordReview(any(), any(), any(), any());
        verify(noamGateway).recordReview(eq(LEGACY), eq(SPANISH), eq("lex-caber"), eq("AGAIN"));
    }

    @Test
    void spanishUnknownVerdictTokenIsIgnoredButStripped() throws IOException {
        writeSpanishTopics("Ser y estar");
        when(noamGateway.isAvailable(any(), any())).thenReturn(true);
        queueText("(caber) s1\n(pala) s2");
        String cid = json(postChat(spanishBody("Ser y estar", "caber, pala"))).get("conversationId").asText();

        when(noamGateway.createLexemes(any(), any())).thenReturn(List.of("lex-caber"));
        queueText("Corrección.\n\n===EVALUACIÓN===\n(caber) CORRECTO\n(pala) MAS_O_MENOS");
        JsonNode resp = json(postChat(chatBody("Mis traducciones.", "sonnet-4-6", null, cid)));

        assertThat(resp.get("answer").asText()).doesNotContain("===EVALUACIÓN===");
        verify(noamGateway).createLexemes(SPANISH, List.of(new LexemeDraft("caber", null)));
        verify(noamGateway).recordReview(eq(LEGACY), eq(SPANISH), eq("lex-caber"), eq("GOOD"));
    }

    @Test
    void spanishAnswerUntouchedWhenNoamUnavailable() throws IOException {
        writeSpanishTopics("Ser y estar");
        // Default mock: isAvailable() is false.
        queueText("(caber) s1");
        String cid = json(postChat(spanishBody("Ser y estar", "caber"))).get("conversationId").asText();

        String stray = "Corrección.\n\n===EVALUACIÓN===\n(caber) CORRECTO";
        queueText(stray);
        JsonNode resp = json(postChat(chatBody("Mi traducción.", "sonnet-4-6", null, cid)));

        assertThat(resp.get("answer").asText()).isEqualTo(stray);
        verify(noamGateway, never()).createLexemes(any(), any());
        verify(noamGateway, never()).recordReview(any(), any(), any(), any());
    }

    @Test
    void spanishSentenceListStillParsesIntoCards() throws IOException {
        writeSpanishTopics("Ser y estar");
        when(noamGateway.isAvailable(any(), any())).thenReturn(true);
        queueText("(caber) I'm surprised.\n(pala) It's a shame.");

        JsonNode resp = json(postChat(spanishBody("Ser y estar", "caber, pala")));

        assertThat(resp.get("sentences").isArray()).isTrue();
        assertThat(resp.get("sentences")).hasSize(2);
        verify(noamGateway, never()).createLexemes(any(), any());
    }

    @Test
    void spanishVerdictOnlyReplyPersistsPlaceholderNotEmpty() throws IOException {
        // A reply that is ONLY the ===EVALUACIÓN=== block (no prose before it) must never
        // persist as an empty assistant turn — ConversationStore.apiMessages() drops empty
        // content into a message with zero content blocks, which the Anthropic API rejects
        // on every later turn, permanently bricking the conversation.
        writeSpanishTopics("Ser y estar");
        when(noamGateway.isAvailable(any(), any())).thenReturn(true);
        queueText("(caber) Only this matches.");
        String cid = json(postChat(spanishBody("Ser y estar", "caber"))).get("conversationId").asText();

        when(noamGateway.createLexemes(any(), any())).thenReturn(List.of("lex-1"));
        queueText("===EVALUACIÓN===\n(caber) CORRECTO");
        JsonNode resp = json(postChat(chatBody("Mi traducción.", "sonnet-4-6", null, cid)));

        String answer = resp.get("answer").asText();
        assertThat(answer).isNotBlank();
        assertThat(answer).doesNotContain("===EVALUACIÓN===");

        // The conversation must still be usable afterward.
        queueText("Ok, siguiente oración.");
        ResponseEntity<String> next = postChat(chatBody("Otra traducción.", "sonnet-4-6", null, cid));
        assertThat(next.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    // ── 谈: spoken Spanish conversation (own coach type, never touches noam) ── //

    private static final String CONVERSATION_OPENING = "¡Hola! ¿Qué tal el día?\n===TEMA===\nSaludo";

    /** Starts a 谈 chat whose opening reply is {@link #CONVERSATION_OPENING}; returns its id. */
    private String startSpanishConversation() {
        queueText(CONVERSATION_OPENING);
        return json(postChat(coachBody("spanish-conversation"))).get("conversationId").asText();
    }

    /** One user reply in a 谈 chat, answered with {@code tutorReply}. */
    private JsonNode converse(String cid, String userMessage, String tutorReply) {
        queueText(tutorReply);
        return json(postChat(chatBody(userMessage, "opus-4-8", null, cid)));
    }

    private String firstPreview() {
        return json(rest.getForEntity(url("/api/conversations"), String.class)).get(0).get("preview").asText();
    }

    @Test
    void chat_startSpanishConversation_mintsChatWithOpeningInstructionAndConversationPersona() {
        when(noamGateway.isAvailable(any(), any())).thenReturn(true);
        queueText(CONVERSATION_OPENING);

        var resp = postChat(coachBody("spanish-conversation"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        var call = gatewayCalls.get(0);
        assertThat(call.system()).contains("===CORRECCIONES===").contains("===TEMA===")
                .doesNotContain("===EVALUACIÓN===");
        assertThat(roles(call)).containsExactly("user");
        assertThat(textOf(call.messages().get(0))).isEqualTo("Empieza la conversación.");
        var cid = json(resp).get("conversationId").asText();
        var messages = json(rest.getForEntity(url("/api/conversations/" + cid), String.class));
        assertThat(messages.get(0).get("content").asText()).isEqualTo("Empieza la conversación.");
        var items = json(rest.getForEntity(url("/api/conversations"), String.class));
        assertThat(items.get(0).get("coachType").asText()).isEqualTo("spanish-conversation");
    }

    @Test
    void chat_startSpanishConversationWithMessageTopicOrFiles_returns400() throws IOException {
        var withMessage = coachBody("spanish-conversation");
        withMessage.put("message", "Hola");
        var withTopic = coachBody("spanish-conversation");
        withTopic.put("topic", "Viajes");

        var messageResp = postChat(withMessage);
        var topicResp = postChat(withTopic);
        var filesResp = postChatMultipart(coachBody("spanish-conversation"),
                List.of(new PartFile("notes.md", "text/markdown", "# hi".getBytes(UTF_8))));

        assertThat(messageResp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(messageResp).get("message").asText()).contains("message must be blank");
        assertThat(topicResp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(filesResp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(filesResp).get("message").asText()).contains("files are not allowed");
        assertThat(gatewayCalls).isEmpty();
        try (var paths = Files.list(CONV_DIR)) {
            assertThat(paths.filter(Files::isRegularFile).toList()).isEmpty();
        }
    }

    @Test
    void chat_spanishConversationReplyWithCorrections_returnsSpokenTextAndCorrections() {
        var cid = startSpanishConversation();

        var resp = converse(cid, "Ayer yo he ido al trabajo en bici",
                "¡Qué deportista! ¿Cuánto tardas?\n===CORRECCIONES===\n"
                        + "Ayer yo he ido → Ayer fui — con «ayer» se usa el indefinido\n===TEMA===\nTransporte");

        assertThat(resp.get("answer").asText()).isEqualTo("¡Qué deportista! ¿Cuánto tardas?");
        assertThat(resp.get("corrections")).hasSize(1);
        var item = resp.get("corrections").get(0);
        assertThat(item.get("original").asText()).isEqualTo("Ayer yo he ido");
        assertThat(item.get("corrected").asText()).isEqualTo("Ayer fui");
        assertThat(item.get("explanation").asText()).isEqualTo("con «ayer» se usa el indefinido");
    }

    @Test
    void chat_spanishConversationReplyWithoutCorrections_returnsEmptyCorrections() {
        queueText(CONVERSATION_OPENING);

        var resp = json(postChat(coachBody("spanish-conversation")));

        assertThat(resp.get("answer").asText()).isEqualTo("¡Hola! ¿Qué tal el día?");
        assertThat(resp.get("corrections").isArray()).isTrue();
        assertThat(resp.get("corrections")).isEmpty();
    }

    @Test
    void chat_otherCoach_correctionsNull() {
        queueText("Hello there.");

        var resp = json(postChat(chatBody("hi", "opus-4-8", null, null)));

        assertThat(resp.get("corrections").isNull()).isTrue();
    }

    /** One user reply in a 谈 chat carrying {@code "forgiving": forgiving}, answered with {@code tutorReply}. */
    private JsonNode converseForgiving(String cid, String userMessage, boolean forgiving, String tutorReply) {
        queueText(tutorReply);
        var body = chatBody(userMessage, "opus-4-8", null, cid);
        body.put("forgiving", forgiving);
        return json(postChat(body));
    }

    @Test
    void chat_conversationTurnWithForgivingTrue_sendsForgivingClauseInSystemPrompt() {
        var cid = startSpanishConversation();

        converseForgiving(cid, "yo sabo", true, "Vale.\n===TEMA===\nVerbos");

        var call = gatewayCalls.get(gatewayCalls.size() - 1);
        assertThat(call.system()).isEqualTo(SPANISH.prompts().conversationPersona() + "\n\n"
                + SPANISH.prompts().conversationForgiving());
    }

    @Test
    void chat_conversationTurnWithoutForgiving_sendsPlainPersona() {
        var cid = startSpanishConversation();

        converse(cid, "yo sabo", "Vale.\n===TEMA===\nVerbos");
        converseForgiving(cid, "yo sabo", false, "Vale.\n===TEMA===\nVerbos");

        assertThat(gatewayCalls).hasSize(3);
        assertThat(gatewayCalls.get(1).system()).isEqualTo(SPANISH.prompts().conversationPersona());
        assertThat(gatewayCalls.get(2).system()).isEqualTo(SPANISH.prompts().conversationPersona());
    }

    @Test
    void chat_spanishConversationTurn_persistsRawAnswerAndResendsItInHistory() {
        var cid = startSpanishConversation();
        var raw = "Vale. ¿Y tú?\n===CORRECCIONES===\nyo sabo → yo sé — irregular\n===TEMA===\nVerbos";
        converse(cid, "yo sabo", raw);

        converse(cid, "Bien", "Genial.\n===TEMA===\nVerbos");

        var call = gatewayCalls.get(gatewayCalls.size() - 1);
        assertThat(textOf(call.messages().get(1))).isEqualTo(CONVERSATION_OPENING);
        assertThat(textOf(call.messages().get(3))).isEqualTo(raw);
    }

    @Test
    void history_spanishConversation_derivesSpokenContentAndCorrections() {
        var cid = startSpanishConversation();
        converse(cid, "yo sabo", "Vale. ¿Y tú?\n===CORRECCIONES===\nyo sabo → yo sé — irregular\n===TEMA===\nVerbos");

        var messages = json(rest.getForEntity(url("/api/conversations/" + cid), String.class));

        assertThat(messages.get(0).get("corrections").isNull()).isTrue();
        assertThat(messages.get(1).get("content").asText()).isEqualTo("¡Hola! ¿Qué tal el día?");
        assertThat(messages.get(1).get("corrections")).isEmpty();
        assertThat(messages.get(2).get("content").asText()).isEqualTo("yo sabo");
        assertThat(messages.get(2).get("corrections").isNull()).isTrue();
        assertThat(messages.get(3).get("content").asText()).isEqualTo("Vale. ¿Y tú?");
        assertThat(messages.get(3).get("corrections")).hasSize(1);
        assertThat(messages.get(3).get("corrections").get(0).get("corrected").asText()).isEqualTo("yo sé");
        assertThat(messages.get(3).get("sentences").isNull()).isTrue();
    }

    @Test
    void history_otherCoach_correctionsNull() {
        queueText("Hello there.");
        var cid = json(postChat(chatBody("hi", "opus-4-8", null, null))).get("conversationId").asText();

        var messages = json(rest.getForEntity(url("/api/conversations/" + cid), String.class));

        messages.forEach(m -> assertThat(m.get("corrections").isNull()).isTrue());
    }

    @Test
    void conversations_newSpanishConversation_previewIsFlagConversacion() {
        startSpanishConversation();

        assertThat(firstPreview()).isEqualTo("🇪🇸 Conversación");
    }

    @Test
    void chat_spanishConversationBeforeThirdReply_topicNotCaptured() {
        var cid = startSpanishConversation();

        converse(cid, "Bien, trabajando desde casa", "¿Te gusta?\n===TEMA===\nTrabajo remoto");
        converse(cid, "Sí, mucho", "¿Por qué?\n===TEMA===\nTrabajo remoto");

        assertThat(firstPreview()).isEqualTo("🇪🇸 Conversación");
    }

    @Test
    void chat_spanishConversationThirdReply_capturesTopicIntoPreview() {
        var cid = startSpanishConversation();
        converse(cid, "Bien, trabajando desde casa", "¿Te gusta?\n===TEMA===\nTrabajo remoto");
        converse(cid, "Sí, mucho", "¿Por qué?\n===TEMA===\nTrabajo remoto");

        converse(cid, "No pierdo tiempo", "Claro.\n===TEMA===\nTrabajo remoto");

        assertThat(firstPreview()).isEqualTo("🇪🇸 🎤 Trabajo remoto");
    }

    @Test
    void chat_spanishConversationAfterCapture_topicNotOverwritten() {
        var cid = startSpanishConversation();
        converse(cid, "Uno", "a\n===TEMA===\nTrabajo remoto");
        converse(cid, "Dos", "b\n===TEMA===\nTrabajo remoto");
        converse(cid, "Tres", "c\n===TEMA===\nTrabajo remoto");

        converse(cid, "Cuatro", "d\n===TEMA===\nViajes");

        assertThat(firstPreview()).isEqualTo("🇪🇸 🎤 Trabajo remoto");
    }

    @Test
    void chat_spanishConversationThirdReplyWithoutTopicLine_capturesOnNextReply() {
        var cid = startSpanishConversation();
        converse(cid, "Uno", "a\n===TEMA===\nComida");
        converse(cid, "Dos", "b\n===TEMA===\nComida");
        converse(cid, "Tres", "c sin tema");
        assertThat(firstPreview()).isEqualTo("🇪🇸 Conversación");

        converse(cid, "Cuatro", "d\n===TEMA===\nViajes");

        assertThat(firstPreview()).isEqualTo("🇪🇸 🎤 Viajes");
    }

    @Test
    void chat_spanishConversation_neverCallsNoam() {
        when(noamGateway.isAvailable(any(), any())).thenReturn(true);
        var cid = startSpanishConversation();

        converse(cid, "Ayer yo he ido", "Vale.\n===CORRECCIONES===\nAyer yo he ido → Ayer fui — indefinido\n"
                + "===TEMA===\nTrabajo");

        verifyNoInteractions(noamGateway);
    }

    @Test
    void unknownCoachTypeReturns400() {
        ResponseEntity<String> resp = postChat(coachBody("guru-9000"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(resp).get("message").asText()).contains("guru-9000");
    }

    @Test
    void coachChatCreatesConversationWithScenarioSystemPromptAndSyntheticUserTurn() throws IOException {
        writeCooPrompt("00-README.md", "docs only");
        writeCooPrompt("01-prd.md", "SCENARIO BODY");
        queueText("What is your first move?");

        ResponseEntity<String> resp = postChat(coachBody("chief-operating-officer"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode body = json(resp);
        String cid = body.get("conversationId").asText();
        assertThat(cid).isNotBlank();
        assertThat(body.get("answer").asText()).isEqualTo("What is your first move?");

        // Claude got persona + whole scenario file as system, and only the synthetic turn.
        GatewayCall call = gatewayCalls.get(gatewayCalls.size() - 1);
        assertThat(call.system()).contains("Chief Operating Officer").contains("SCENARIO BODY");
        assertThat(roles(call)).containsExactly("user");
        assertThat(textOf(call.messages().get(0))).isEqualTo(OPENING_INSTRUCTION);

        // Persisted and rehydrated as a normal visible user message.
        assertThat(Files.readAllLines(CONV_DIR.resolve(cid + ".jsonl"))).hasSize(2);
        JsonNode messages = json(rest.getForEntity(url("/api/conversations/" + cid), String.class));
        assertThat(messages.get(0).get("role").asText()).isEqualTo("user");
        assertThat(messages.get(0).get("content").asText()).isEqualTo(OPENING_INSTRUCTION);
    }

    @Test
    void cooSystemPromptEnforcesUkrainianAndBansStageDirections() throws IOException {
        writeCooPrompt("01-prd.md", "SCENARIO BODY");
        queueText("Перше запитання?");

        postChat(coachBody("chief-operating-officer"));

        // The language and style rules are part of the gateway contract on every call.
        GatewayCall call = gatewayCalls.get(gatewayCalls.size() - 1);
        assertThat(call.system()).contains("Ukrainian").contains("stage directions");
    }

    @Test
    void normalChatSendsNoSystemPrompt() {
        queueText("ok");

        postChat(chatBody("hi", "opus-4-8", null, null));

        assertThat(gatewayCalls.get(gatewayCalls.size() - 1).system()).isNull();
    }

    @Test
    void coachChatPersistsCoachMetaSidecar() throws IOException {
        writeCooPrompt("01-prd.md", "SCENARIO BODY");
        queueText("opening question");

        String cid = json(postChat(coachBody("chief-operating-officer")))
                .get("conversationId").asText();

        JsonNode meta = mapper.readTree(Files.readString(CONV_DIR.resolve(cid + ".meta.json")));
        assertThat(meta.get("coachType").asText()).isEqualTo("chief-operating-officer");
        assertThat(meta.get("promptFile").asText()).isEqualTo("01-prd.md");
    }

    @Test
    void coachFollowUpReusesStoredScenarioWithoutReselection() throws IOException {
        writeCooPrompt("01-prd.md", "SCENARIO BODY");
        queueText("opening question");
        queueText("follow-up answer");
        String cid = json(postChat(coachBody("chief-operating-officer")))
                .get("conversationId").asText();
        // A new scenario appearing later must not be picked up by follow-up turns.
        writeCooPrompt("99-other.md", "OTHER BODY");

        postChat(chatBody("here is my PRD", "opus-4-8", null, cid));

        GatewayCall secondCall = gatewayCalls.get(1);
        assertThat(secondCall.system()).contains("SCENARIO BODY").doesNotContain("OTHER BODY");
        assertThat(roles(secondCall)).containsExactly("user", "assistant", "user");
    }

    @Test
    void coachScenarioSelectionSkipsReadmeAndNonMarkdown() throws IOException {
        writeCooPrompt("00-README.md", "docs");
        writeCooPrompt("notes.txt", "not a scenario");
        writeCooPrompt(".hidden.md", "junk");
        writeCooPrompt("02-org.md", "ORG SCENARIO");
        queueText("opening question");

        String cid = json(postChat(coachBody("chief-operating-officer")))
                .get("conversationId").asText();

        JsonNode meta = mapper.readTree(Files.readString(CONV_DIR.resolve(cid + ".meta.json")));
        assertThat(meta.get("promptFile").asText()).isEqualTo("02-org.md");
    }

    @Test
    void coachChatWithNoEligibleScenarioReturns500() throws IOException {
        writeCooPrompt("00-README.md", "docs only");

        ResponseEntity<String> resp = postChat(coachBody("chief-operating-officer"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(gatewayCalls).isEmpty();
    }

    @Test
    void coachTypeOnExistingConversationReturns400() {
        queueText("a1");
        String cid = json(postChat(chatBody("q1", "opus-4-8", null, null)))
                .get("conversationId").asText();

        Map<String, Object> body = coachBody("chief-operating-officer");
        body.put("conversationId", cid);
        ResponseEntity<String> resp = postChat(body);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(resp).get("message").asText()).contains("new chat");
        assertThat(store.loadMessages(cid)).hasSize(2);
    }

    @Test
    void coachInitWithNonBlankMessageReturns400() {
        Map<String, Object> body = coachBody("chief-operating-officer");
        body.put("message", "hi");

        ResponseEntity<String> resp = postChat(body);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(gatewayCalls).isEmpty();
    }

    @Test
    void coachConversationListItemShowsScenarioNameAndCoachType() throws IOException {
        writeCooPrompt("03-kpi-okr.md", "SCENARIO BODY");
        queueText("opening question");
        String cid = json(postChat(coachBody("chief-operating-officer")))
                .get("conversationId").asText();

        JsonNode items = json(rest.getForEntity(url("/api/conversations"), String.class));

        assertThat(items).hasSize(1);
        assertThat(items.get(0).get("conversationId").asText()).isEqualTo(cid);
        assertThat(items.get(0).get("preview").asText()).isEqualTo("COO · kpi okr");
        assertThat(items.get(0).get("coachType").asText()).isEqualTo("chief-operating-officer");
    }

    @Test
    void plainConversationListItemHasNullCoachType() {
        queueText("ok");
        postChat(chatBody("plain question", "opus-4-8", null, null));

        JsonNode items = json(rest.getForEntity(url("/api/conversations"), String.class));

        assertThat(items.get(0).get("preview").asText()).isEqualTo("plain question");
        assertThat(items.get(0).get("coachType").isNull()).isTrue();
    }

    @Test
    void archivingCoachConversationRemovesMetaSidecar() throws IOException {
        writeCooPrompt("01-prd.md", "SCENARIO BODY");
        queueText("opening question");
        String cid = json(postChat(coachBody("chief-operating-officer")))
                .get("conversationId").asText();
        assertThat(Files.exists(CONV_DIR.resolve(cid + ".meta.json"))).isTrue();

        rest.exchange(url("/api/conversations/" + cid), HttpMethod.DELETE, null, String.class);

        assertThat(Files.exists(CONV_DIR.resolve(cid + ".meta.json"))).isFalse();
        assertThat(Files.exists(CONV_DIR.resolve("archive").resolve(cid + ".jsonl.gz"))).isTrue();
    }

    @Test
    void getFavicon_whenChatPageLoads_servesYellowBrainSvgIcon() {
        var html = rest.getForEntity(url("/"), String.class);
        assertThat(html.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(html.getBody()).contains("<link rel=\"icon\" type=\"image/svg+xml\" href=\"favicon.svg\">");

        var icon = rest.getForEntity(url("/favicon.svg"), String.class);
        assertThat(icon.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(icon.getHeaders().getContentType()).hasToString("image/svg+xml");
        assertThat(icon.getBody()).contains("#FFD43B");
    }

    // ── Commit 3 (new): Parse Claude Architect question replies ────────────── //

    @Test
    void claudeChatResponseParsesQuestionIntoStemAndOptions() throws IOException {
        writeClaudePrompt("1.1 Agentic loops.md", "content");
        String reply = "A tricky scenario.\nWhat is the right approach?\n\nA) Alpha.\nB) Bravo.\nC) Charlie.\nD) Delta.";
        queueText(reply);

        JsonNode resp = json(postChat(claudeBody("1.1 Agentic loops")));

        assertThat(resp.get("sentences").isNull()).isTrue();
        JsonNode q = resp.get("question");
        assertThat(q).isNotNull();
        assertThat(q.get("stem").asText()).isEqualTo("A tricky scenario.\nWhat is the right approach?");
        assertThat(q.get("options")).hasSize(4);
        assertThat(q.get("options").get(0).get("letter").asText()).isEqualTo("A");
        assertThat(q.get("options").get(0).get("text").asText()).isEqualTo("Alpha.");
        assertThat(q.get("options").get(1).get("letter").asText()).isEqualTo("B");
        assertThat(q.get("options").get(2).get("letter").asText()).isEqualTo("C");
        assertThat(q.get("options").get(3).get("letter").asText()).isEqualTo("D");
        assertThat(q.get("options").get(3).get("text").asText()).isEqualTo("Delta.");
    }

    @Test
    void claudeFeedbackReplyHasNullQuestion() throws IOException {
        writeClaudePrompt("1.1 Agentic loops.md", "content");
        queueText("Correct — A. Hooks give deterministic ordering of side effects.");

        JsonNode resp = json(postChat(claudeBody("1.1 Agentic loops")));

        assertThat(resp.get("question").isNull()).isTrue();
        assertThat(resp.get("answer").asText()).contains("Correct");
    }

    @Test
    void claudeReplyWithTextAfterOptionsHasNullQuestion() throws IOException {
        writeClaudePrompt("1.1 Agentic loops.md", "content");
        queueText("Stem line.\nA) Alpha.\nB) Bravo.\nC) Charlie.\nD) Delta.\nExtra trailing line.");

        JsonNode resp = json(postChat(claudeBody("1.1 Agentic loops")));

        assertThat(resp.get("question").isNull()).isTrue();
    }

    @Test
    void claudeReplyWithThreeOptionsHasNullQuestion() throws IOException {
        writeClaudePrompt("1.1 Agentic loops.md", "content");
        queueText("Stem line.\nA) Alpha.\nB) Bravo.\nC) Charlie.");

        JsonNode resp = json(postChat(claudeBody("1.1 Agentic loops")));

        assertThat(resp.get("question").isNull()).isTrue();
    }

    @Test
    void claudeReplyWithoutStemHasNullQuestion() throws IOException {
        writeClaudePrompt("1.1 Agentic loops.md", "content");
        queueText("A) Alpha.\nB) Bravo.\nC) Charlie.\nD) Delta.");

        JsonNode resp = json(postChat(claudeBody("1.1 Agentic loops")));

        assertThat(resp.get("question").isNull()).isTrue();
    }

    @Test
    void claudeReplyWithWrongLetterOrderHasNullQuestion() throws IOException {
        writeClaudePrompt("1.1 Agentic loops.md", "content");
        queueText("Stem.\nA) Alpha.\nB) Bravo.\nD) Delta.\nC) Charlie.");

        JsonNode resp = json(postChat(claudeBody("1.1 Agentic loops")));

        assertThat(resp.get("question").isNull()).isTrue();
    }

    @Test
    void plainChatResponseHasNullQuestionEvenWhenReplyMatchesFormat() {
        queueText("Stem.\nA) Alpha.\nB) Bravo.\nC) Charlie.\nD) Delta.");

        JsonNode resp = json(postChat(chatBody("hi", "sonnet-4-6", null, null)));

        assertThat(resp.get("question").isNull()).isTrue();
    }

    @Test
    void getClaudeConversationDerivesQuestionsForAssistantMessages() throws IOException {
        writeClaudePrompt("1.1 Agentic loops.md", "content");
        String questionReply = "Which is correct?\nA) Alpha.\nB) Bravo.\nC) Charlie.\nD) Delta.";
        String feedbackReply = "Correct! A is right because hooks are deterministic.";
        queueText(questionReply);
        String cid = json(postChat(claudeBody("1.1 Agentic loops"))).get("conversationId").asText();
        queueText(feedbackReply);
        postChat(chatBody("A) Alpha.", "sonnet-4-6", null, cid));

        var messages = json(rest.getForEntity(url("/api/conversations/" + cid), String.class));

        // user turns: question null
        assertThat(messages.get(0).get("role").asText()).isEqualTo("user");
        assertThat(messages.get(0).get("question").isNull()).isTrue();
        // first assistant (question-shaped): question non-null
        assertThat(messages.get(1).get("role").asText()).isEqualTo("assistant");
        assertThat(messages.get(1).get("question")).isNotNull();
        assertThat(messages.get(1).get("question").get("options")).hasSize(4);
        // second user: question null
        assertThat(messages.get(2).get("question").isNull()).isTrue();
        // second assistant (feedback): question null
        assertThat(messages.get(3).get("question").isNull()).isTrue();

        // Raw JSONL on disk must not contain "question"
        try (var lines = Files.lines(CONV_DIR.resolve(cid + ".jsonl"))) {
            lines.forEach(line -> assertThat(line).doesNotContain("\"question\""));
        }
    }

    @Test
    void getSpanishConversationHasNullQuestion() throws IOException {
        writeSpanishTopics("Ser y estar");
        queueText("Stem.\nA) Alpha.\nB) Bravo.\nC) Charlie.\nD) Delta.");

        var startResp = json(postChat(spanishBody("Ser y estar", "caber")));
        var cid = startResp.get("conversationId").asText();

        var messages = json(rest.getForEntity(url("/api/conversations/" + cid), String.class));
        messages.forEach(m -> assertThat(m.get("question").isNull()).isTrue());
    }

    // Issue #9: feedback reply with A-D lines at end must not be parsed as a quiz question
    @Test
    void claudeFeedbackWithTrailingOptionLines_hasNullQuestion() throws IOException {
        writeClaudePrompt("1.1 Agentic loops.md", "content");
        queueText("""
                The correct answer was A. Here is why each option is right or wrong:
                A) Hooks — correct because they provide deterministic ordering of side effects.
                B) Promises — incorrect because they are resolved asynchronously.
                C) Events — incorrect because emission order is not guaranteed.
                D) Callbacks — incorrect because they do not enforce a specific ordering.""");

        JsonNode resp = json(postChat(claudeBody("1.1 Agentic loops")));

        assertThat(resp.get("question").isNull()).isTrue();
    }

    // Issue #2: unknown coachType in a sidecar must not kill the entire sidebar listing
    @Test
    void listConversations_withUnknownCoachTypeInSidecar_doesNotCrashAndReturnsBothEntries()
            throws IOException {
        queueText("plain answer");
        String goodId = json(postChat(chatBody("hi", "opus-4-8", null, null)))
                .get("conversationId").asText();

        String badId = "corrupt-sidecar-000";
        Files.writeString(CONV_DIR.resolve(badId + ".jsonl"),
                "{\"role\":\"user\",\"content\":\"hello\",\"model\":\"opus-4-8\"}\n");
        Files.writeString(CONV_DIR.resolve(badId + ".meta.json"),
                "{\"coachType\":\"unknown-future-coach\"}");

        ResponseEntity<String> resp = rest.getForEntity(url("/api/conversations"), String.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        var ids = new ArrayList<String>();
        json(resp).forEach(item -> ids.add(item.get("conversationId").asText()));
        assertThat(ids).contains(goodId);
        assertThat(ids).contains(badId);
    }

    // Issue #3: file attachments on a Claude Architect start must be rejected
    @Test
    void claudeArchitectChatStart_withFileAttachment_returns400() throws IOException {
        writeClaudePrompt("1.1 Agentic loops.md", "content");

        var resp = postChatMultipart(claudeBody("1.1 Agentic loops"),
                List.of(new PartFile("notes.txt", "text/plain", "data".getBytes(UTF_8))));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
    }

    // Issue #8: a failed attachment upload must not leave an orphan .meta.json sidecar
    @Test
    void spanishChatStart_withDisallowedAttachmentType_leavesNoOrphanSidecar() throws IOException {
        writeSpanishTopics("Ser y estar");

        var resp = postChatMultipart(spanishBody("Ser y estar", null),
                List.of(new PartFile("data.bin", "application/octet-stream", new byte[10])));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        long metaCount = Files.exists(CONV_DIR)
                ? Files.list(CONV_DIR).filter(p -> p.toString().endsWith(".meta.json")).count()
                : 0L;
        assertThat(metaCount).isZero();
    }

    // Issue #10: removing a scenario file must not expose internal paths in the 500 response
    @Test
    void coachFollowUp_whenScenarioFileRemoved_returns500WithoutInternalPath() throws IOException {
        writeCooPrompt("01-scenario.md", "SCENARIO CONTENT");
        queueText("opening answer");
        String cid = json(postChat(coachBody("chief-operating-officer")))
                .get("conversationId").asText();

        Files.delete(cooDir().resolve("01-scenario.md"));

        ResponseEntity<String> resp = postChat(chatBody("follow-up?", "opus-4-8", null, cid));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        String message = json(resp).get("message").asText();
        assertThat(message).doesNotContain(COACHES_DIR.toString());
    }

    // ----------------------------------------------------------------------- //
    // 字 word-quiz mode — ephemeral translate → check, no JSONL persistence
    // ----------------------------------------------------------------------- //

    private ResponseEntity<String> postTranslate(Map<String, Object> body) {
        return rest.postForEntity(url("/api/spanish/words/translate"), body, String.class);
    }

    private ResponseEntity<String> postCheck(Map<String, Object> body) {
        return rest.postForEntity(url("/api/spanish/words/check"), body, String.class);
    }

    @Test
    void spanishWordsTranslate_happyPath_returnsSetIdAndItems() {
        queueText("(caber en) fit\n(cabar) dig\n(pala) shovel\n(cráneo) skull");

        var resp = postTranslate(Map.of("words", "caber en, cabar, pala, cráneo"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode node = json(resp);
        assertThat(node.get("setId").asText()).isNotBlank();
        assertThat(node.get("items")).hasSize(4);

        // All four english values present (order varies due to shuffle)
        List<String> englishList = new ArrayList<>();
        node.get("items").forEach(item -> englishList.add(item.get("prompt").asText()));
        assertThat(englishList).containsExactlyInAnyOrder("fit", "dig", "shovel", "skull");

        // Hints: ceil(len/4) leading chars of each word kept; rest → · (U+00B7); spaces preserved
        Map<String, String> expectedHint = Map.of(
                "fit",    "ca··· e·",   // caber en
                "dig",    "ca···",                  // cabar
                "shovel", "p···",                        // pala
                "skull",  "cr····");           // cráneo
        node.get("items").forEach(item -> {
            String eng = item.get("prompt").asText();
            assertThat(item.get("hint").asText()).isEqualTo(expectedHint.get(eng));
        });

        assertThat(gatewayCalls).hasSize(1);
    }

    @Test
    void spanishWordsTranslate_hintRevealsStartOfEachWord() {
        // Each word shows its first letter(s); longer words reveal more (ceil(len/4)).
        queueText("(ser compatible) to be compatible\n(corresponder) to reciprocate");

        var resp = postTranslate(Map.of("words", "ser compatible, corresponder"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        Map<String, String> hintByEnglish = new java.util.HashMap<>();
        json(resp).get("items").forEach(item ->
                hintByEnglish.put(item.get("prompt").asText(), item.get("hint").asText()));
        assertThat(hintByEnglish.get("to be compatible")).isEqualTo("s·· com·······");
        assertThat(hintByEnglish.get("to reciprocate")).isEqualTo("cor·········");
    }

    @Test
    void spanishWordsTranslate_stripsTranslationBeforeSplittingOnComma() {
        // A comma inside the (ignored) translation must not fabricate a 5th "Spanish" word.
        // The scripted reply even offers a 5th line; the fix keeps the LLM input at 4 tokens.
        queueText("(Tomar medidas) to take measures\n(Jugárselo) to risk it all\n"
                + "(Estar regulado) to be regulated\n(Fiarse) to trust\n"
                + "(Arriesgarlo todo) to put everything on the line");

        String words = "Tomar medidas — вживати заходів\n"
                + "Jugárselo — ризикувати всім, ставити все на карту\n"
                + "Estar regulado — бути врегульованим\n"
                + "Fiarse — довіряти";
        var resp = postTranslate(Map.of("words", words));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(resp).get("items")).hasSize(4);
        assertThat(gatewayCalls).hasSize(1);

        // The LLM receives exactly the four clean Spanish tokens — no Cyrillic, no phantom line.
        GatewayCall call = gatewayCalls.get(0);
        assertThat(textOf(call.messages().get(0)))
                .isEqualTo("Tomar medidas\nJugárselo\nEstar regulado\nFiarse");
    }

    @Test
    void spanishWordsCheck_lenientGrading_flagsCorrectAndWrong() {
        queueText("(caber en) fit\n(cabar) dig\n(pala) shovel\n(cráneo) skull");
        var translateResp = json(postTranslate(Map.of("words", "caber en, cabar, pala, cráneo")));
        String setId = translateResp.get("setId").asText();

        // Build answers in the shuffled order the translate response returned
        Map<String, String> answerByEnglish = new HashMap<>();
        answerByEnglish.put("fit",    "caber en");  // exact match → correct
        answerByEnglish.put("dig",    "wrong");      // deliberate miss → incorrect
        answerByEnglish.put("shovel", "PALA");       // case-insensitive → correct
        answerByEnglish.put("skull",  "CRANEO");     // accent-insensitive → correct
        List<String> answers = new ArrayList<>();
        for (JsonNode item : translateResp.get("items"))
            answers.add(answerByEnglish.getOrDefault(item.get("prompt").asText(), ""));

        Map<String, Object> checkBody = new HashMap<>();
        checkBody.put("setId", setId);
        checkBody.put("answers", answers);
        var checkResp = json(postCheck(checkBody));

        assertThat(checkResp.get("results")).hasSize(4);
        long correctCount = 0;
        for (JsonNode result : checkResp.get("results")) {
            if (result.get("correct").asBoolean()) correctCount++;
            assertThat(result.get("answer").asText()).isNotBlank();  // original revealed
        }
        assertThat(correctCount).isEqualTo(3);
        assertThat(gatewayCalls).hasSize(1);  // no extra gateway call for check
    }

    @Test
    void spanishWordsTranslate_itemsCarryFullSpanish() {
        // Each item ships the full Spanish word (for click-to-reveal) alongside the masked hint.
        queueText("(caber en) to fit\n(cráneo) skull");

        var resp = json(postTranslate(Map.of("words", "caber en, cráneo")));

        Map<String, String> spanishByEnglish = new HashMap<>();
        Map<String, String> hintByEnglish = new HashMap<>();
        for (JsonNode item : resp.get("items")) {
            spanishByEnglish.put(item.get("prompt").asText(), item.get("answer").asText());
            hintByEnglish.put(item.get("prompt").asText(), item.get("hint").asText());
        }
        assertThat(spanishByEnglish.get("to fit")).isEqualTo("caber en");
        assertThat(spanishByEnglish.get("skull")).isEqualTo("cráneo");
        assertThat(hintByEnglish.get("skull")).isEqualTo("cr····");  // hint stays masked
    }

    @Test
    void spanishWordsCheck_fullHintUsed_setsFullHintFlag() {
        queueText("(caber en) to fit\n(cráneo) skull");
        var translateResp = json(postTranslate(Map.of("words", "caber en, cráneo")));
        String setId = translateResp.get("setId").asText();

        // Answer both correctly (using the payload's full word); flag only the first row.
        List<String> answers = new ArrayList<>();
        List<Boolean> hintsUsed = new ArrayList<>();
        for (JsonNode item : translateResp.get("items")) {
            answers.add(item.get("answer").asText());
            hintsUsed.add(answers.size() == 1);
        }

        Map<String, Object> checkBody = new HashMap<>();
        checkBody.put("setId", setId);
        checkBody.put("answers", answers);
        checkBody.put("hintsUsed", hintsUsed);
        var results = json(postCheck(checkBody)).get("results");

        assertThat(results).hasSize(2);
        assertThat(results.get(0).get("correct").asBoolean()).isTrue();
        assertThat(results.get(0).get("fullHint").asBoolean()).isTrue();
        assertThat(results.get(1).get("correct").asBoolean()).isTrue();
        assertThat(results.get(1).get("fullHint").asBoolean()).isFalse();
        assertThat(gatewayCalls).hasSize(1);  // grading uses no LLM
    }

    @Test
    void spanishWordsCheck_fullHintButWrong_isIncorrect() {
        queueText("(cráneo) skull");
        var translateResp = json(postTranslate(Map.of("words", "cráneo")));
        String setId = translateResp.get("setId").asText();

        Map<String, Object> checkBody = new HashMap<>();
        checkBody.put("setId", setId);
        checkBody.put("answers", List.of("wrong"));
        checkBody.put("hintsUsed", List.of(true));
        var result = json(postCheck(checkBody)).get("results").get(0);

        assertThat(result.get("correct").asBoolean()).isFalse();  // red dominates
        assertThat(result.get("fullHint").asBoolean()).isTrue();
    }

    @Test
    void spanishWordsCheck_withExpiredSetId_returns404() {
        Map<String, Object> body = new HashMap<>();
        body.put("setId", "nonexistentsetid000");
        body.put("answers", List.of());

        var resp = postCheck(body);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(json(resp).get("message").asText()).contains("expired");
    }

    @Test
    void spanishWordsCheck_isEphemeral_leavesNoConversationFiles() throws IOException {
        queueText("(cráneo) skull\n(pala) shovel");
        var translateResp = json(postTranslate(Map.of("words", "cráneo, pala")));
        String setId = translateResp.get("setId").asText();

        Map<String, Object> body = new HashMap<>();
        body.put("setId", setId);
        body.put("answers", List.of("cráneo", "pala"));
        postCheck(body);

        // No JSONL or meta.json files — the quiz is entirely ephemeral
        if (Files.exists(CONV_DIR)) {
            try (var paths = Files.list(CONV_DIR)) {
                assertThat(paths
                        .filter(p -> p.toString().endsWith(".jsonl")
                                || p.toString().endsWith(".meta.json"))
                        .toList()).isEmpty();
            }
        }
        assertThat(json(rest.getForEntity(url("/api/conversations"), String.class))).isEmpty();
    }

    @Test
    void spanishWordsTranslate_withBlankWords_returns400() {
        var resp = postTranslate(Map.of("words", "   "));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(gatewayCalls).isEmpty();
    }

    @Test
    void spanishWordsTranslate_withUnparseableOutput_returns500() {
        queueText("This is just prose that does not match the format at all.");

        var resp = postTranslate(Map.of("words", "caber, pala"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(json(resp).get("message").asText()).containsIgnoringCase("parse");
    }

    @Test
    void spanishWordsTranslate_stripsSurroundingParentheses() {
        // Each entry wrapped in parens; stored original and LLM input must be unwrapped.
        queueText("(fundirse el dinero) to blow all one's money\n(bahía) bay");

        var resp = json(postTranslate(Map.of("words", "(fundirse el dinero)\n(bahía)")));

        Map<String, String> spanishByEnglish = new HashMap<>();
        for (JsonNode item : resp.get("items"))
            spanishByEnglish.put(item.get("prompt").asText(), item.get("answer").asText());
        assertThat(spanishByEnglish.get("to blow all one's money")).isEqualTo("fundirse el dinero");
        assertThat(spanishByEnglish.get("bay")).isEqualTo("bahía");

        // The LLM receives the clean tokens — no parentheses.
        assertThat(textOf(gatewayCalls.get(0).messages().get(0)))
                .isEqualTo("fundirse el dinero\nbahía");
    }

    @Test
    void spanishWordsCheck_parenthesisedInput_gradesCleanAnswerCorrect() {
        queueText("(fundirse el dinero) to blow all one's money\n(astutos) cunning");
        var t = json(postTranslate(Map.of("words", "(fundirse el dinero)\n(astutos)")));

        Map<String, String> ans = Map.of(
                "to blow all one's money", "fundirse el dinero",
                "cunning", "astutos");
        List<String> answers = new ArrayList<>();
        for (JsonNode item : t.get("items"))
            answers.add(ans.get(item.get("prompt").asText()));

        Map<String, Object> body = new HashMap<>();
        body.put("setId", t.get("setId").asText());
        body.put("answers", answers);
        var check = json(postCheck(body));

        long correct = 0;
        for (JsonNode r : check.get("results"))
            if (r.get("correct").asBoolean()) correct++;
        assertThat(correct).isEqualTo(2);
    }

    @Test
    void words_unknownLanguage_notFound() {
        var response = rest.postForEntity(url("/api/klingon/words/translate"), Map.of("words", "qapla"), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        verifyNoInteractions(gateway);
    }

    @Test
    void coachTopics_unknownLanguageKey_notFound() {
        var response = rest.getForEntity(url("/api/coaches/klingon/topics"), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    private ResponseEntity<String> postSeed(Map<String, Object> body) {
        return rest.postForEntity(url("/api/spanish/words/seed"), body, String.class);
    }

    @Test
    void seedMintsSetWithMaskedHintsAndNoLlmCall() {
        List<Map<String, Object>> items = List.of(
                Map.of("lexemeId", "lex-1", "term", "caber", "gloss", "to fit"),
                Map.of("lexemeId", "lex-2", "term", "pala", "gloss", "shovel"),
                Map.of("lexemeId", "lex-3", "term", "cráneo", "gloss", "skull"));

        var resp = postSeed(Map.of("items", items));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode node = json(resp);
        assertThat(node.get("setId").asText()).isNotBlank();
        assertThat(node.get("items")).hasSize(3);

        Map<String, String> expectedSpanish = Map.of(
                "to fit", "caber",
                "shovel", "pala",
                "skull", "cráneo");
        Map<String, String> expectedHint = Map.of(
                "to fit", "ca···",
                "shovel", "p···",
                "skull", "cr····");
        node.get("items").forEach(item -> {
            String eng = item.get("prompt").asText();
            assertThat(item.get("answer").asText()).isEqualTo(expectedSpanish.get(eng));
            assertThat(item.get("hint").asText()).isEqualTo(expectedHint.get(eng));
        });

        verifyNoInteractions(gateway);
    }

    @Test
    void seededSetIsGradedByCheck() {
        List<Map<String, Object>> items = List.of(
                Map.of("lexemeId", "lex-1", "term", "caber", "gloss", "to fit"),
                Map.of("lexemeId", "lex-2", "term", "pala", "gloss", "shovel"));

        var seedResp = json(postSeed(Map.of("items", items)));
        String setId = seedResp.get("setId").asText();

        Map<String, String> answerByEnglish = Map.of(
                "to fit", "caber",   // exact match → correct
                "shovel", "wrong");  // deliberate miss → incorrect
        List<String> answers = new ArrayList<>();
        for (JsonNode item : seedResp.get("items"))
            answers.add(answerByEnglish.get(item.get("prompt").asText()));

        Map<String, Object> checkBody = new HashMap<>();
        checkBody.put("setId", setId);
        checkBody.put("answers", answers);
        var results = json(postCheck(checkBody)).get("results");

        assertThat(results).hasSize(2);
        Map<String, JsonNode> resultByEnglish = new HashMap<>();
        results.forEach(r -> resultByEnglish.put(r.get("prompt").asText(), r));
        assertThat(resultByEnglish.get("to fit").get("correct").asBoolean()).isTrue();
        assertThat(resultByEnglish.get("to fit").get("fullHint").asBoolean()).isFalse();
        assertThat(resultByEnglish.get("shovel").get("correct").asBoolean()).isFalse();
    }

    @Test
    void seedRejectsEmptyList() {
        var resp = postSeed(Map.of("items", List.of()));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(resp).get("message").asText()).isNotBlank();
    }

    @Test
    void seedStoresLexemeIdAlignedWithShuffledResponse() {
        List<Map<String, Object>> items = List.of(
                Map.of("lexemeId", "lex-1", "term", "caber", "gloss", "to fit"),
                Map.of("lexemeId", "lex-2", "term", "pala", "gloss", "shovel"),
                Map.of("lexemeId", "lex-3", "term", "cráneo", "gloss", "skull"));
        Map<String, String> lexemeIdBySpanish = Map.of(
                "caber", "lex-1",
                "pala", "lex-2",
                "cráneo", "lex-3");

        var seedResp = json(postSeed(Map.of("items", items)));
        String setId = seedResp.get("setId").asText();
        JsonNode respItems = seedResp.get("items");

        // take() is single-use — this must be the only call against this setId.
        List<WordPair> stored = wordSetStore.take(setId).orElseThrow();

        assertThat(stored).hasSize(respItems.size());
        for (int i = 0; i < stored.size(); i++) {
            String spanish = respItems.get(i).get("answer").asText();
            assertThat(stored.get(i).target()).isEqualTo(spanish);
            assertThat(stored.get(i).lexemeId()).isEqualTo(lexemeIdBySpanish.get(spanish));
        }
    }

    @Test
    void seedRejectsBlankSpanish() {
        var resp = postSeed(Map.of("items", List.of(Map.of("term", "", "gloss", "to fit"))));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(resp).get("message").asText()).isNotBlank();
    }

    @Test
    void seedRejectsBlankEnglish() {
        var resp = postSeed(Map.of("items", List.of(Map.of("term", "caber", "gloss", ""))));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(resp).get("message").asText()).isNotBlank();
    }

    @Test
    void seedRejectsAbsentItems() {
        var resp = postSeed(Map.of());

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(resp).get("message").asText()).isNotBlank();
    }

    @Test
    void seedAllowsBlankLexemeId() {
        var resp = postSeed(Map.of("items",
                List.of(Map.of("term", "caber", "gloss", "to fit", "lexemeId", ""))));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void seedAllowsAbsentLexemeId() {
        var resp = postSeed(Map.of("items", List.of(Map.of("term", "caber", "gloss", "to fit"))));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void seedRejectsNullItem() {
        Map<String, Object> body = new HashMap<>();
        List<Object> items = new ArrayList<>();
        items.add(null);
        body.put("items", items);

        var resp = postSeed(body);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(resp).get("message").asText()).isNotBlank();
    }

    @Test
    void seedShufflesResponseOrder() {
        List<Map<String, Object>> items = new ArrayList<>();
        List<String> original = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            // Letters only: stripEdges (finding 6) trims trailing digits, which would
            // otherwise collapse "es0".."es11" down to the same word "es".
            String suffix = String.valueOf((char) ('a' + i));
            items.add(Map.of("term", "es" + suffix, "gloss", "en" + suffix));
            original.add("es" + suffix);
        }

        var seedResp = json(postSeed(Map.of("items", items)));
        List<String> returned = new ArrayList<>();
        for (JsonNode item : seedResp.get("items"))
            returned.add(item.get("answer").asText());

        assertThat(returned).containsExactlyInAnyOrderElementsOf(original);
        assertThat(returned).isNotEqualTo(original);
    }

    @Test
    void seedStripsEdgePunctuationFromSpanish() {
        var seedResp = json(postSeed(Map.of("items",
                List.of(Map.of("term", "(caber)", "gloss", "to fit")))));

        JsonNode item = seedResp.get("items").get(0);
        assertThat(item.get("answer").asText()).isEqualTo("caber");
        assertThat(item.get("hint").asText()).isEqualTo("ca···");
    }

    @Test
    void checkPostsOneReviewPerLexemeWithMappedGrades() {
        List<Map<String, Object>> items = List.of(
                Map.of("lexemeId", "lex-good", "term", "caber", "gloss", "to fit"),
                Map.of("lexemeId", "lex-hard", "term", "pala", "gloss", "shovel"),
                Map.of("lexemeId", "lex-again", "term", "cráneo", "gloss", "skull"));

        var seedResp = json(postSeed(Map.of("items", items)));
        String setId = seedResp.get("setId").asText();

        Map<String, String> answerByEnglish = Map.of(
                "to fit", "caber",   // clean correct
                "shovel", "pala",   // correct, but full hint revealed
                "skull", "wrong");  // wrong
        List<String> answers = new ArrayList<>();
        List<Boolean> hintsUsed = new ArrayList<>();
        for (JsonNode item : seedResp.get("items")) {
            String english = item.get("prompt").asText();
            answers.add(answerByEnglish.get(english));
            hintsUsed.add("shovel".equals(english));
        }

        Map<String, Object> checkBody = new HashMap<>();
        checkBody.put("setId", setId);
        checkBody.put("answers", answers);
        checkBody.put("hintsUsed", hintsUsed);
        var resp = postCheck(checkBody);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(noamGateway).recordReview(eq(LEGACY), eq(SPANISH), eq("lex-good"), eq("GOOD"));
        verify(noamGateway).recordReview(eq(LEGACY), eq(SPANISH), eq("lex-hard"), eq("HARD"));
        verify(noamGateway).recordReview(eq(LEGACY), eq(SPANISH), eq("lex-again"), eq("AGAIN"));
    }

    @Test
    void checkPostsNoReviewsForTypedWordList() {
        // Default mock: isAvailable() is false, so translate's backfill is a no-op and
        // every pair keeps a null lexemeId — check() has nothing to report.
        queueText("(caber) to fit\n(pala) shovel");
        var t = json(postTranslate(Map.of("words", "caber, pala")));

        Map<String, String> answerByEnglish = Map.of("to fit", "caber", "shovel", "wrong");
        List<String> answers = new ArrayList<>();
        for (JsonNode item : t.get("items"))
            answers.add(answerByEnglish.get(item.get("prompt").asText()));

        Map<String, Object> checkBody = new HashMap<>();
        checkBody.put("setId", t.get("setId").asText());
        checkBody.put("answers", answers);
        var resp = postCheck(checkBody);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(noamGateway, never()).recordReview(any(), any(), any(), any());
    }

    @Test
    void wordTranslateRegistersLexemesWhenNoamAvailable() {
        when(noamGateway.isAvailable(any(), any())).thenReturn(true);
        when(noamGateway.createLexemes(any(), any())).thenReturn(List.of("lex-1", "lex-2"));
        queueText("(caber) to fit\n(pala) shovel");

        var resp = postTranslate(Map.of("words", "caber, pala"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(noamGateway).createLexemes(SPANISH, List.of(
                new LexemeDraft("caber", "to fit"),
                new LexemeDraft("pala", "shovel")));
    }

    @Test
    void wordCheckReportsReviewsForHandTypedSet() {
        when(noamGateway.isAvailable(any(), any())).thenReturn(true);
        when(noamGateway.createLexemes(any(), any())).thenReturn(List.of("lex-good", "lex-hard", "lex-again"));
        queueText("(caber) to fit\n(pala) shovel\n(cráneo) skull");

        var t = json(postTranslate(Map.of("words", "caber, pala, cráneo")));

        Map<String, String> answerByEnglish = Map.of(
                "to fit", "caber",   // clean correct
                "shovel", "pala",   // correct, but full hint revealed
                "skull", "wrong");  // wrong
        List<String> answers = new ArrayList<>();
        List<Boolean> hintsUsed = new ArrayList<>();
        for (JsonNode item : t.get("items")) {
            String english = item.get("prompt").asText();
            answers.add(answerByEnglish.get(english));
            hintsUsed.add("shovel".equals(english));
        }

        Map<String, Object> checkBody = new HashMap<>();
        checkBody.put("setId", t.get("setId").asText());
        checkBody.put("answers", answers);
        checkBody.put("hintsUsed", hintsUsed);
        var resp = postCheck(checkBody);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(noamGateway).recordReview(eq(LEGACY), eq(SPANISH), eq("lex-good"), eq("GOOD"));
        verify(noamGateway).recordReview(eq(LEGACY), eq(SPANISH), eq("lex-hard"), eq("HARD"));
        verify(noamGateway).recordReview(eq(LEGACY), eq(SPANISH), eq("lex-again"), eq("AGAIN"));
    }

    @Test
    void wordTranslateSkipsNoamWhenUnavailable() {
        // Default mock: isAvailable() is false.
        queueText("(caber) to fit\n(pala) shovel");

        var resp = postTranslate(Map.of("words", "caber, pala"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode node = json(resp);
        assertThat(node.get("items")).hasSize(2);
        verify(noamGateway, never()).createLexemes(any(), any());
        verify(noamGateway, never()).recordReview(any(), any(), any(), any());
    }

    @Test
    void wordCheckSkipsWordWhoseLexemeIdIsNull() {
        when(noamGateway.isAvailable(any(), any())).thenReturn(true);
        when(noamGateway.createLexemes(any(), any())).thenReturn(Arrays.asList("lex-1", null));
        queueText("(caber) to fit\n(pala) shovel");

        var t = json(postTranslate(Map.of("words", "caber, pala")));

        Map<String, String> answerByEnglish = Map.of("to fit", "caber", "shovel", "pala");
        List<String> answers = new ArrayList<>();
        for (JsonNode item : t.get("items"))
            answers.add(answerByEnglish.get(item.get("prompt").asText()));

        Map<String, Object> checkBody = new HashMap<>();
        checkBody.put("setId", t.get("setId").asText());
        checkBody.put("answers", answers);
        var resp = postCheck(checkBody);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(noamGateway, times(1)).recordReview(any(), any(), any(), any());
    }

    @Test
    void wordSeedStillUsesClientSuppliedIds() {
        List<Map<String, Object>> items = List.of(
                Map.of("lexemeId", "lex-1", "term", "caber", "gloss", "to fit"));

        var resp = postSeed(Map.of("items", items));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(noamGateway, never()).createLexemes(any(), any());
    }

    @Test
    void checkStillGradesWhenNoamIsDown() {
        doThrow(new NoamUnavailableException("noam is down"))
                .when(noamGateway).recordReview(any(), any(), any(), any());
        List<Map<String, Object>> items = List.of(
                Map.of("lexemeId", "lex-1", "term", "caber", "gloss", "to fit"),
                Map.of("lexemeId", "lex-2", "term", "pala", "gloss", "shovel"));

        var seedResp = json(postSeed(Map.of("items", items)));
        String setId = seedResp.get("setId").asText();

        Map<String, String> answerByEnglish = Map.of("to fit", "caber", "shovel", "wrong");
        List<String> answers = new ArrayList<>();
        for (JsonNode item : seedResp.get("items"))
            answers.add(answerByEnglish.get(item.get("prompt").asText()));

        Map<String, Object> checkBody = new HashMap<>();
        checkBody.put("setId", setId);
        checkBody.put("answers", answers);
        var resp = postCheck(checkBody);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode results = json(resp).get("results");
        assertThat(results).hasSize(2);
        Map<String, JsonNode> resultByEnglish = new HashMap<>();
        results.forEach(r -> resultByEnglish.put(r.get("prompt").asText(), r));
        assertThat(resultByEnglish.get("to fit").get("correct").asBoolean()).isTrue();
        assertThat(resultByEnglish.get("shovel").get("correct").asBoolean()).isFalse();
        // The outage is swallowed per word, so a failure on one does not skip the rest.
        verify(noamGateway).recordReview(eq(LEGACY), eq(SPANISH), eq("lex-1"), eq("GOOD"));
        verify(noamGateway).recordReview(eq(LEGACY), eq(SPANISH), eq("lex-2"), eq("AGAIN"));
    }

    @Test
    void spanishChatWithoutTopic_wordsSeed_persistsAndSystemHasNoTema() throws IOException {
        queueText("(cráneo) Use this skull.\n(pala) The shovel is big.");

        var resp = postChat(spanishBody(null, "cráneo, pala"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        JsonNode node = json(resp);
        assertThat(node.get("sentences").isArray()).isTrue();

        // Conversation is persisted
        String cid = node.get("conversationId").asText();
        assertThat(Files.exists(CONV_DIR.resolve(cid + ".jsonl"))).isTrue();

        // System prompt has the tutor but no "Tema de práctica" clause
        GatewayCall call = gatewayCalls.get(gatewayCalls.size() - 1);
        assertThat(call.system()).contains("tutor de español");
        assertThat(call.system()).doesNotContain("Tema de práctica");
    }

    @Test
    void indexHtml_modeButtons_haveTooltipAttributes() {
        var html = rest.getForObject(url("/index.html"), String.class);
        assertThat(html).contains("data-tooltip=\"language mode\"");
        assertThat(html).contains("data-tooltip=\"words mode\"");
    }

    @Test
    void styleCss_containsTooltipRule() {
        var css = rest.getForObject(url("/style.css"), String.class);
        assertThat(css).contains("[data-tooltip]");
    }

    @Test
    void scriptJs_sentenceCardClick_appendsTrailingNewline() {
        var js = rest.getForObject(url("/script.js"), String.class);
        assertThat(js).contains("card.dataset.sentence + '\\n'");
    }

    @Test
    void scriptJs_markedRenderer_opensLinksInNewTab() {
        var js = rest.getForObject(url("/script.js"), String.class);
        assertThat(js).contains("target=\"_blank\" rel=\"noopener noreferrer\"");
    }

    @Test
    void scriptJs_sendMessage_hasAbortController() {
        var js = rest.getForObject(url("/script.js"), String.class);
        assertThat(js).contains("AbortController");
    }

    @Test
    void scriptJs_humanizeError_mapsFailedToFetch() {
        var js = rest.getForObject(url("/script.js"), String.class);
        assertThat(js).contains("humanizeError");
    }

    @Test
    void scriptJs_failurePath_offersRetry() {
        var js = rest.getForObject(url("/script.js"), String.class);
        assertThat(js).contains("Retry");
    }

    @Test
    void scriptJs_humanizeError_declaredExactlyOnce() {
        var js = rest.getForObject(url("/script.js"), String.class);
        assertThat(js.split("function humanizeError", -1)).hasSize(2);
    }

    // ----------------------------------------------------------------------- //
    // Rollback of failed turns (fix: duplicate user turn / phantom conversation)
    // ----------------------------------------------------------------------- //

    @Test
    void chatFailureOnExistingConversation_rollsBackUserTurn_soRetryDoesNotDuplicate() {
        queueText("first answer");
        var cid = json(postChat(chatBody("q1", "opus-4-8", null, null)))
                .get("conversationId").asText();
        assertThat(store.loadMessages(cid)).hasSize(2);

        doThrow(new RuntimeException("upstream boom"))
                .when(gateway).createMessage(any(), anyInt(), any(), any(), any());
        assertThat(postChat(chatBody("again", "opus-4-8", null, cid)).getStatusCode())
                .isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        var afterFailure = store.loadMessages(cid);
        assertThat(afterFailure).hasSize(2);
        assertThat(afterFailure.get(1).role()).isEqualTo(Role.ASSISTANT);

        restoreGatewayAnswer();
        queueText("retry answer");
        assertThat(postChat(chatBody("again", "opus-4-8", null, cid)).getStatusCode())
                .isEqualTo(HttpStatus.OK);
        var afterRetry = store.loadMessages(cid);
        assertThat(afterRetry).hasSize(4);
        long againCount = afterRetry.stream()
                .filter(m -> m.role() == Role.USER && "again".equals(m.content()))
                .count();
        assertThat(againCount).isEqualTo(1);
    }

    @Test
    void chatFailureOnNewConversation_leavesNoPhantomConversation() throws IOException {
        doThrow(new RuntimeException("upstream boom"))
                .when(gateway).createMessage(any(), anyInt(), any(), any(), any());

        assertThat(postChat(chatBody("hi", "opus-4-8", null, null)).getStatusCode())
                .isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);

        assertThat(json(rest.getForEntity(url("/api/conversations"), String.class))).isEmpty();
        try (var paths = Files.list(CONV_DIR)) {
            assertThat(paths.filter(p -> p.toString().endsWith(".jsonl")).toList()).isEmpty();
        }
    }

    @Test
    void chatFailureWithAttachment_rollsBackUserTurnAndDeletesUpload() throws IOException {
        doThrow(new RuntimeException("upstream boom"))
                .when(gateway).createMessage(any(), anyInt(), any(), any(), any());

        var resp = postChatMultipart(
                chatBody("review", "opus-4-8", null, null),
                List.of(new PartFile("img.png", "image/png",
                        new byte[]{(byte) 0x89, 'P', 'N', 'G'})));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);
        assertThat(deleted).contains("file_test_0001");
        assertThat(json(rest.getForEntity(url("/api/conversations"), String.class))).isEmpty();
    }

    @Test
    void coachStartFailure_removesSidecar() throws IOException {
        writeCooPrompt("01-prd.md", "SCENARIO");
        doThrow(new RuntimeException("upstream boom"))
                .when(gateway).createMessage(any(), anyInt(), any(), any(), any());

        assertThat(postChat(coachBody("chief-operating-officer")).getStatusCode())
                .isEqualTo(HttpStatus.INTERNAL_SERVER_ERROR);

        try (var paths = Files.list(CONV_DIR)) {
            var leftovers = paths
                    .filter(p -> p.toString().endsWith(".jsonl") || p.toString().endsWith(".meta.json"))
                    .toList();
            assertThat(leftovers).isEmpty();
        }
    }

    @Test
    void noamConfig_languagesConfigured_returnsBaseUrlAndProfilePerLanguage() {
        var response = rest.getForEntity(url("/api/noam/config"), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        var body = json(response);
        assertThat(body.get("baseUrl").asText()).isEqualTo("http://localhost:8080/api/v1");
        // Both come from coach.noam.languages.<code>; the flat-id fallback is covered by AppConfigTest.
        assertThat(body.get("profiles")).isEqualTo(mapper.valueToTree(
                Map.of("es", "profile-test-1", "en", "profile-test-en")));
        assertThat(body.size()).isEqualTo(2);
    }

    @Test
    void noamConfigNeverExposesUserId() {
        var response = rest.getForEntity(url("/api/noam/config"), String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(response.getBody()).contains("profile-test-1");
        assertThat(response.getBody()).doesNotContain("userId");
        assertThat(response.getBody()).doesNotContain("user-test-secret");
        assertThat(response.getBody()).doesNotContain("user-test-en-secret");
    }

    @Test
    void lexemeStatesRouteForwardsIdsAndState() {
        Map<String, Object> body = new HashMap<>();
        body.put("lexemeIds", List.of("id1", "id2"));
        body.put("state", "KNOWN");

        var response = rest.postForEntity(url("/api/noam/lexeme-states"), body, String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        verify(noamGateway).setLexemeStates(eq(LEGACY), eq(SPANISH), eq(List.of("id1", "id2")), eq("KNOWN"));
    }

    @Test
    void lexemeStates_languageEs_forwardsWithSpanishProfile() {
        var body = Map.of("lexemeIds", List.of("id1"), "state", "IGNORED", "language", "es");

        var response = rest.postForEntity(url("/api/noam/lexeme-states"), body, String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        verify(noamGateway).setLexemeStates(eq(LEGACY), eq(SPANISH), eq(List.of("id1")), eq("IGNORED"));
    }

    @Test
    void lexemeStates_unknownLanguage_badRequestAndNothingForwarded() {
        var body = Map.of("lexemeIds", List.of("id1"), "state", "KNOWN", "language", "xx");

        var response = rest.postForEntity(url("/api/noam/lexeme-states"), body, String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        verify(noamGateway, never()).setLexemeStates(any(), any(), any(), any());
    }

    @Test
    void lexemeStatesRejectsUnknownState() {
        Map<String, Object> body = new HashMap<>();
        body.put("lexemeIds", List.of("id1"));
        body.put("state", "BANANA");

        var response = rest.postForEntity(url("/api/noam/lexeme-states"), body, String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(response).get("message").asText()).isNotBlank();
    }

    @Test
    void lexemeStatesRejectsMissingState() {
        Map<String, Object> body = new HashMap<>();
        body.put("lexemeIds", List.of("id1"));

        var response = rest.postForEntity(url("/api/noam/lexeme-states"), body, String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(response).get("message").asText()).isNotBlank();
    }

    @Test
    void lexemeStatesWithNoIdsIsANoOp() {
        Map<String, Object> body = new HashMap<>();
        body.put("lexemeIds", List.of());
        body.put("state", "KNOWN");

        var response = rest.postForEntity(url("/api/noam/lexeme-states"), body, String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        verifyNoInteractions(noamGateway);
    }

    @Test
    void lexemeStatesReportsNoamDownAs502() {
        doThrow(new NoamUnavailableException("noam is down"))
                .when(noamGateway).setLexemeStates(any(), any(), any(), any());
        Map<String, Object> body = new HashMap<>();
        body.put("lexemeIds", List.of("id1"));
        body.put("state", "KNOWN");

        var response = rest.postForEntity(url("/api/noam/lexeme-states"), body, String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.BAD_GATEWAY);
        assertThat(json(response).get("message").asText()).isNotBlank();
    }

    @Test
    void lexemeStates_noamRejectsRelayedToken_returns401SoTheClientRefreshes() {
        doThrow(new NoamUnauthorizedException("noam rejected the session"))
                .when(noamGateway).setLexemeStates(any(), any(), any(), any());
        Map<String, Object> body = new HashMap<>();
        body.put("lexemeIds", List.of("id1"));
        body.put("state", "KNOWN");

        var response = exchangeAs(TOKEN_U, HttpMethod.POST, "/api/noam/lexeme-states", body);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(json(response).get("message").asText()).isNotBlank();
    }

    // ----------------------------------------------------------------------- //
    // Signed-in users: per-user folders (Bearer token → users/<uuid>/)
    // ----------------------------------------------------------------------- //

    static final UUID USER_U = UUID.fromString("11111111-1111-1111-1111-111111111111");
    static final UUID USER_V = UUID.fromString("22222222-2222-2222-2222-222222222222");
    static final NoamCaller LEGACY = new NoamCaller.Legacy();
    static final String TOKEN_U = "tok-u";
    static final String TOKEN_V = "tok-v";

    private ResponseEntity<String> exchangeAs(String token, HttpMethod method, String path, Object body) {
        var headers = new HttpHeaders();
        if (token != null) headers.setBearerAuth(token);
        return rest.exchange(url(path), method, new HttpEntity<>(body, headers), String.class);
    }

    private ResponseEntity<String> postChatAs(String token, Map<String, Object> body) {
        return exchangeAs(token, HttpMethod.POST, "/api/chat", body);
    }

    /** Start a plain chat as {@code token} (null = anonymous) and return its conversation id. */
    private String startChatAs(String token, String message) {
        var resp = postChatAs(token, chatBody(message, "opus-4-8", null, null));
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        return json(resp).get("conversationId").asText();
    }

    private static Path userDir(UUID id) {
        return CONV_DIR.resolve("users").resolve(id.toString());
    }

    private static List<String> fileNames(Path dir) throws IOException {
        if (!Files.exists(dir)) return List.of();
        try (var paths = Files.list(dir)) {
            return paths.map(p -> p.getFileName().toString()).toList();
        }
    }

    @Test
    void noamLexemeStates_withBearer_callsGatewayWithTokenCaller() {
        Map<String, Object> body = new HashMap<>();
        body.put("lexemeIds", List.of("id1"));
        body.put("state", "KNOWN");

        var response = exchangeAs(TOKEN_U, HttpMethod.POST, "/api/noam/lexeme-states", body);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        verify(noamGateway).setLexemeStates(eq(new NoamCaller.Token(TOKEN_U)), eq(SPANISH), eq(List.of("id1")), eq("KNOWN"));
    }

    @Test
    void wordCheck_withBearer_reportsReviewsWithTokenCaller() {
        var seedResp = json(postSeed(Map.of("items", List.of(
                Map.of("lexemeId", "lex-1", "term", "caber", "gloss", "to fit")))));
        Map<String, Object> checkBody = new HashMap<>();
        checkBody.put("setId", seedResp.get("setId").asText());
        checkBody.put("answers", List.of("caber"));
        checkBody.put("hintsUsed", List.of(false));

        var response = exchangeAs(TOKEN_U, HttpMethod.POST, "/api/spanish/words/check", checkBody);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        verify(noamGateway).recordReview(eq(new NoamCaller.Token(TOKEN_U)), eq(SPANISH), eq("lex-1"), eq("GOOD"));
    }

    @Test
    void spanishVerdicts_withBearer_reportReviewsWithTokenCaller() throws IOException {
        writeSpanishTopics("Ser y estar");
        when(noamGateway.isAvailable(any(), any())).thenReturn(true);
        queueText("(caber) s1");
        String cid = json(postChatAs(TOKEN_U, spanishBody("Ser y estar", "caber")))
                .get("conversationId").asText();

        when(noamGateway.createLexemes(any(), any())).thenReturn(List.of("lex-caber"));
        queueText("Corrección.\n\n===EVALUACIÓN===\n(caber) CORRECTO");
        postChatAs(TOKEN_U, chatBody("Mis traducciones.", "sonnet-4-6", null, cid));

        verify(noamGateway, times(2)).isAvailable(new NoamCaller.Token(TOKEN_U), SPANISH);
        verify(noamGateway).recordReview(eq(new NoamCaller.Token(TOKEN_U)), eq(SPANISH), eq("lex-caber"), eq("GOOD"));
    }

    @Test
    void chat_withBearer_persistsUnderUserDir() throws IOException {
        String cid = startChatAs(TOKEN_U, "hola");

        assertThat(Files.readAllLines(userDir(USER_U).resolve(cid + ".jsonl"))).hasSize(2);
        assertThat(Files.exists(CONV_DIR.resolve(cid + ".jsonl"))).isFalse();
    }

    @Test
    void chat_noBearer_persistsInLegacyRoot() throws IOException {
        String cid = startChatAs(null, "hola");

        assertThat(Files.readAllLines(CONV_DIR.resolve(cid + ".jsonl"))).hasSize(2);
        assertThat(Files.exists(CONV_DIR.resolve("users"))).isFalse();
    }

    @Test
    void chat_invalidBearer_returns401() {
        var resp = postChatAs("tok-expired", chatBody("hola", "opus-4-8", null, null));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(json(resp).get("message").asText()).isEqualTo("Session expired");
        assertThat(gatewayCalls).isEmpty();
        assertThat(CONV_DIR.toFile().list()).isEmpty();
    }

    @Test
    void chat_authServiceDown_returns503() {
        when(authClient.authenticate("tok-down")).thenThrow(new AuthUnavailableException("down"));

        var resp = postChatAs("tok-down", chatBody("hola", "opus-4-8", null, null));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(gatewayCalls).isEmpty();
    }

    @Test
    void chat_firstAuthenticatedTurn_writesUserJsonSnapshot() throws IOException {
        startChatAs(TOKEN_U, "hola");

        var snapshot = mapper.readTree(Files.readString(userDir(USER_U).resolve("user.json")));
        assertThat(snapshot.get("userId").asText()).isEqualTo(USER_U.toString());
        assertThat(snapshot.get("email").asText()).isEqualTo("u@example.com");
        assertThat(Instant.parse(snapshot.get("lastSeenAt").asText())).isBeforeOrEqualTo(Instant.now());
    }

    @Test
    void chat_emailChanged_rewritesUserJsonSnapshot() throws IOException {
        startChatAs(TOKEN_U, "hola");
        when(authClient.authenticate("tok-u-renamed")).thenReturn(Optional.of(
                new AuthenticatedUser(USER_U, "renamed@example.com", Set.of(), Optional.empty())));

        startChatAs("tok-u-renamed", "otra");

        var snapshot = mapper.readTree(Files.readString(userDir(USER_U).resolve("user.json")));
        assertThat(snapshot.get("email").asText()).isEqualTo("renamed@example.com");
    }

    @Test
    void plainChat_withBearer_createsNoMetaSidecar() throws IOException {
        String cid = startChatAs(TOKEN_U, "hola");

        assertThat(fileNames(userDir(USER_U))).containsExactlyInAnyOrder(cid + ".jsonl", "user.json");
    }

    @Test
    void coachTopicChat_withBearer_writesSidecarIntoUserDir() throws IOException {
        writeClaudePrompt("1.1 Agentic loops.md", "content");

        var resp = postChatAs(TOKEN_U, claudeBody("1.1 Agentic loops"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        String cid = json(resp).get("conversationId").asText();
        assertThat(Files.exists(userDir(USER_U).resolve(cid + ".meta.json"))).isTrue();
        assertThat(Files.exists(CONV_DIR.resolve(cid + ".meta.json"))).isFalse();
        var items = json(exchangeAs(TOKEN_U, HttpMethod.GET, "/api/conversations", null));
        assertThat(items.get(0).get("coachType").asText()).isEqualTo("claude-architect");
    }

    @Test
    void chat_continueOwnConversation_resendsHistoryFromUserDir() throws IOException {
        String cid = startChatAs(TOKEN_U, "q1");

        var resp = postChatAs(TOKEN_U, chatBody("q2", "opus-4-8", null, cid));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(Files.readAllLines(userDir(USER_U).resolve(cid + ".jsonl"))).hasSize(4);
        assertThat(roles(gatewayCalls.get(1))).containsExactly("user", "assistant", "user");
    }

    @Test
    void chat_continueWithOtherUsersConversationId_returns404() throws IOException {
        String cid = startChatAs(TOKEN_V, "private");

        var resp = postChatAs(TOKEN_U, chatBody("peek", "opus-4-8", null, cid));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(json(resp).get("message").asText()).isNotBlank();
        assertThat(gatewayCalls).hasSize(1);
        assertThat(Files.exists(userDir(USER_U).resolve(cid + ".jsonl"))).isFalse();
        assertThat(Files.readAllLines(userDir(USER_V).resolve(cid + ".jsonl"))).hasSize(2);
    }

    @Test
    void chat_noBearerUnknownConversationId_staysLenientInLegacy() throws IOException {
        var resp = postChat(chatBody("hola", "opus-4-8", null, "abcdef0123456789abcdef0123456789"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(Files.readAllLines(CONV_DIR.resolve("abcdef0123456789abcdef0123456789.jsonl"))).hasSize(2);
    }

    @Test
    void chat_sameTurnIdFromDifferentUser_doesNotReplayOtherUsersAnswer() throws IOException {
        queueText("for u");
        queueText("for v");
        Map<String, Object> body = chatBody("hola", "sonnet-4-6", null, null);
        body.put("clientTurnId", "same-turn");

        var first = json(postChatAs(TOKEN_U, body));
        var second = json(postChatAs(TOKEN_V, body));

        assertThat(second.get("answer").asText()).isEqualTo("for v");
        String vCid = second.get("conversationId").asText();
        assertThat(vCid).isNotEqualTo(first.get("conversationId").asText());
        assertThat(Files.readAllLines(userDir(USER_V).resolve(vCid + ".jsonl"))).hasSize(2);
        assertThat(gatewayCalls).hasSize(2);
    }

    @Test
    void chat_replayedTurnWithBearer_isAnsweredOnce() throws IOException {
        queueText("first answer");
        Map<String, Object> body = chatBody("hola", "sonnet-4-6", null, null);
        body.put("clientTurnId", "user-replayed-turn");

        String cid = json(postChatAs(TOKEN_U, body)).get("conversationId").asText();
        var replay = json(postChatAs(TOKEN_U, body));

        assertThat(replay.get("conversationId").asText()).isEqualTo(cid);
        assertThat(replay.get("answer").asText()).isEqualTo("first answer");
        assertThat(gatewayCalls).hasSize(1);
    }

    @Test
    void listConversations_withBearer_returnsOnlyOwn() {
        startChatAs(TOKEN_U, "u question");
        startChatAs(TOKEN_V, "v question");
        startChatAs(null, "legacy question");

        var items = json(exchangeAs(TOKEN_U, HttpMethod.GET, "/api/conversations", null));

        assertThat(items.findValuesAsText("preview")).containsExactly("u question");
    }

    @Test
    void listConversations_noBearer_excludesUserDirs() {
        startChatAs(TOKEN_U, "u question");
        startChatAs(null, "legacy question");

        var items = json(rest.getForEntity(url("/api/conversations"), String.class));

        assertThat(items.findValuesAsText("preview")).containsExactly("legacy question");
    }

    @Test
    void getConversation_withBearer_returnsOwnMessages() {
        String cid = startChatAs(TOKEN_U, "mine");

        var resp = exchangeAs(TOKEN_U, HttpMethod.GET, "/api/conversations/" + cid, null);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(resp).findValuesAsText("role")).containsExactly("user", "assistant");
    }

    @Test
    void getConversation_otherUsersId_returns404() {
        String cid = startChatAs(TOKEN_V, "private");

        assertThat(exchangeAs(TOKEN_U, HttpMethod.GET, "/api/conversations/" + cid, null).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(rest.getForEntity(url("/api/conversations/" + cid), String.class).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void deleteConversation_otherUsersId_returns404AndKeepsFile() {
        String cid = startChatAs(TOKEN_V, "private");

        var resp = exchangeAs(TOKEN_U, HttpMethod.DELETE, "/api/conversations/" + cid, null);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(Files.exists(userDir(USER_V).resolve(cid + ".jsonl"))).isTrue();
    }

    @Test
    void deleteConversation_withBearer_archivesIntoUserArchive() {
        String cid = startChatAs(TOKEN_U, "mine");

        var resp = exchangeAs(TOKEN_U, HttpMethod.DELETE, "/api/conversations/" + cid, null);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(resp).get("conversationId").asText()).isEqualTo(cid);
        assertThat(Files.exists(userDir(USER_U).resolve(cid + ".jsonl"))).isFalse();
        assertThat(Files.exists(userDir(USER_U).resolve("archive").resolve(cid + ".jsonl.gz"))).isTrue();
        assertThat(Files.exists(CONV_DIR.resolve("archive"))).isFalse();
    }

    @Test
    void deleteAllConversations_withBearer_archivesOnlyOwnIntoUserArchive() throws IOException {
        startChatAs(TOKEN_U, "u1");
        startChatAs(TOKEN_U, "u2");
        String vCid = startChatAs(TOKEN_V, "v1");
        String legacyCid = startChatAs(null, "legacy");

        var resp = exchangeAs(TOKEN_U, HttpMethod.DELETE, "/api/conversations", null);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(resp).get("count").asInt()).isEqualTo(2);
        assertThat(fileNames(userDir(USER_U).resolve("archive")))
                .singleElement().satisfies(name -> assertThat(name).startsWith("all-").endsWith(".zip"));
        assertThat(fileNames(userDir(USER_U)).stream().filter(n -> n.endsWith(".jsonl"))).isEmpty();
        assertThat(Files.exists(userDir(USER_V).resolve(vCid + ".jsonl"))).isTrue();
        assertThat(Files.exists(CONV_DIR.resolve(legacyCid + ".jsonl"))).isTrue();
        assertThat(Files.exists(CONV_DIR.resolve("archive"))).isFalse();
    }

    @Test
    void deleteAllConversations_noBearer_leavesUserDirsUntouched() throws IOException {
        String uCid = startChatAs(TOKEN_U, "u1");
        startChatAs(null, "legacy");

        var resp = rest.exchange(url("/api/conversations"), HttpMethod.DELETE, null, String.class);

        assertThat(json(resp).get("count").asInt()).isEqualTo(1);
        assertThat(Files.exists(userDir(USER_U).resolve(uCid + ".jsonl"))).isTrue();
        assertThat(Files.exists(userDir(USER_U).resolve("archive"))).isFalse();
        try (ZipFile zf = new ZipFile(CONV_DIR.resolve("archive").resolve(fileNames(CONV_DIR.resolve("archive")).get(0)).toFile())) {
            assertThat(zf.stream().map(ZipEntry::getName).toList()).noneMatch(n -> n.contains(uCid));
        }
    }

    // ----------------------------------------------------------------------- //
    // Admin routes (/api/admin/**), coach.admin.anonymous-access=true (default).
    // The locked mode lives in AdminLockedApiTest (it needs its own context).
    // ----------------------------------------------------------------------- //

    private JsonNode adminGet(String path) {
        var resp = rest.getForEntity(url(path), String.class);
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        return json(resp);
    }

    private static Map<String, JsonNode> byConversationId(JsonNode items) {
        Map<String, JsonNode> out = new HashMap<>();
        items.forEach(item -> out.put(item.get("conversationId").asText(), item));
        return out;
    }

    @Test
    void adminListConversations_anonymousAccessEnabled_returnsAllOwnersWithEmails() {
        String uCid = startChatAs(TOKEN_U, "u question");
        String vCid = startChatAs(TOKEN_V, "v question");
        String legacyCid = startChatAs(null, "legacy question");

        var items = byConversationId(adminGet("/api/admin/conversations"));

        assertThat(items).containsOnlyKeys(uCid, vCid, legacyCid);
        assertThat(items.get(uCid).get("ownerId").asText()).isEqualTo(USER_U.toString());
        assertThat(items.get(uCid).get("ownerEmail").asText()).isEqualTo("u@example.com");
        assertThat(items.get(uCid).get("preview").asText()).isEqualTo("u question");
        assertThat(items.get(vCid).get("ownerEmail").asText()).isEqualTo("v@example.com");
        assertThat(items.get(legacyCid).get("ownerId").isNull()).isTrue();
        assertThat(items.get(legacyCid).get("ownerEmail").isNull()).isTrue();
        assertThat(items.get(legacyCid).get("coachType").isNull()).isTrue();
        assertThat(Instant.parse(items.get(legacyCid).get("updatedAt").asText())).isBeforeOrEqualTo(Instant.now());
    }

    @Test
    void adminListConversations_newestFirstAcrossOwners() throws IOException {
        var now = Instant.now();
        Files.setLastModifiedTime(userDir(USER_U).resolve(startChatAs(TOKEN_U, "oldest") + ".jsonl"),
                FileTime.from(now.minusSeconds(30)));
        Files.setLastModifiedTime(CONV_DIR.resolve(startChatAs(null, "middle") + ".jsonl"),
                FileTime.from(now.minusSeconds(20)));
        Files.setLastModifiedTime(userDir(USER_V).resolve(startChatAs(TOKEN_V, "newest") + ".jsonl"),
                FileTime.from(now.minusSeconds(10)));

        var items = adminGet("/api/admin/conversations");

        assertThat(items.findValuesAsText("preview")).containsExactly("newest", "middle", "oldest");
    }

    @Test
    void adminListConversations_withNonAdminBearer_anonymousAccessEnabled_returnsAll() {
        startChatAs(TOKEN_V, "v question");
        startChatAs(null, "legacy question");

        var resp = exchangeAs(TOKEN_U, HttpMethod.GET, "/api/admin/conversations", null);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(resp)).hasSize(2);
    }

    @Test
    void adminListConversations_filterByUserId_returnsOnlyThatUser() {
        String uCid = startChatAs(TOKEN_U, "u question");
        startChatAs(TOKEN_V, "v question");
        startChatAs(null, "legacy question");

        var items = adminGet("/api/admin/conversations?userId=" + USER_U);

        assertThat(items.findValuesAsText("conversationId")).containsExactly(uCid);
        assertThat(items.get(0).get("ownerEmail").asText()).isEqualTo("u@example.com");
    }

    @Test
    void adminListConversations_legacyFilter_returnsUnownedOnly() {
        startChatAs(TOKEN_U, "u question");
        String legacyCid = startChatAs(null, "legacy question");

        var items = adminGet("/api/admin/conversations?legacy=true");

        assertThat(items.findValuesAsText("conversationId")).containsExactly(legacyCid);
    }

    @Test
    void adminListConversations_legacyFalse_returnsOwnedOnly() {
        String uCid = startChatAs(TOKEN_U, "u question");
        startChatAs(null, "legacy question");

        var items = adminGet("/api/admin/conversations?legacy=false");

        assertThat(items.findValuesAsText("conversationId")).containsExactly(uCid);
    }

    @Test
    void adminListConversations_malformedUserId_returns400() {
        var resp = rest.getForEntity(url("/api/admin/conversations?userId=../etc"), String.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(resp).get("message").asText()).isNotBlank();
    }

    @Test
    void adminListConversations_unknownUserId_returns404() {
        var resp = rest.getForEntity(url("/api/admin/conversations?userId=" + USER_V), String.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void adminListUsers_returnsEmailsAndCounts() {
        startChatAs(TOKEN_U, "u1");
        startChatAs(TOKEN_U, "u2");
        startChatAs(TOKEN_V, "v1");
        startChatAs(null, "legacy");

        var users = adminGet("/api/admin/users");

        assertThat(users).hasSize(2);
        Map<String, JsonNode> byId = new HashMap<>();
        users.forEach(u -> byId.put(u.get("userId").asText(), u));
        assertThat(byId.get(USER_U.toString()).get("email").asText()).isEqualTo("u@example.com");
        assertThat(byId.get(USER_U.toString()).get("conversationCount").asInt()).isEqualTo(2);
        assertThat(byId.get(USER_V.toString()).get("conversationCount").asInt()).isEqualTo(1);
        assertThat(Instant.parse(byId.get(USER_V.toString()).get("lastSeenAt").asText()))
                .isBeforeOrEqualTo(Instant.now());
    }

    @Test
    void adminGetConversation_returnsMessages() {
        String cid = startChatAs(TOKEN_V, "v question");

        var messages = adminGet("/api/admin/users/" + USER_V + "/conversations/" + cid);

        assertThat(messages.findValuesAsText("role")).containsExactly("user", "assistant");
        assertThat(messages.get(0).get("content").asText()).isEqualTo("v question");
    }

    @Test
    void adminGetConversation_wrongOwner_returns404() {
        String cid = startChatAs(TOKEN_V, "v question");

        var resp = rest.getForEntity(url("/api/admin/users/" + USER_U + "/conversations/" + cid), String.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void adminGetConversation_malformedUserId_returns400() {
        var resp = rest.getForEntity(url("/api/admin/users/not-a-uuid/conversations/abc"), String.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(json(resp).get("message").asText()).isNotBlank();
    }

    @Test
    void adminDeleteConversation_archivesIntoOwnersArchive() {
        String cid = startChatAs(TOKEN_V, "v question");

        var resp = rest.exchange(url("/api/admin/users/" + USER_V + "/conversations/" + cid),
                HttpMethod.DELETE, null, String.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(resp).get("status").asText()).isEqualTo("archived");
        assertThat(json(resp).get("conversationId").asText()).isEqualTo(cid);
        assertThat(Files.exists(userDir(USER_V).resolve(cid + ".jsonl"))).isFalse();
        assertThat(Files.exists(userDir(USER_V).resolve("archive").resolve(cid + ".jsonl.gz"))).isTrue();
    }

    @Test
    void adminDeleteConversation_unknownId_returns404() {
        startChatAs(TOKEN_V, "v question");

        var resp = rest.exchange(url("/api/admin/users/" + USER_V + "/conversations/deadbeef"),
                HttpMethod.DELETE, null, String.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    // ── 谈 conversation summary ── //

    private static final String SUMMARY_ANSWER =
            "yo sabo → yo sé\ntener mono de algo — tener muchísimas ganas de algo";

    /** A 谈 chat with two corrected turns; returns its id. */
    private String conversationWithCorrections() {
        var cid = startSpanishConversation();
        converse(cid, "yo sabo", "Vale.\n===CORRECCIONES===\nyo sabo → yo sé — irregular\n===TEMA===\nVerbos");
        converse(cid, "tengo mono", "Ya.\n===TEMA===\nVerbos");
        return cid;
    }

    private ResponseEntity<String> postSummary(String cid) {
        return rest.postForEntity(url("/api/conversations/" + cid + "/summary"),
                Map.of("model", "opus-4-8", "effort", "low"), String.class);
    }

    @Test
    void summary_post_createsSummaryFromTranscriptAndKeepsHistoryUnchanged() {
        var cid = conversationWithCorrections();
        var before = rest.getForEntity(url("/api/conversations/" + cid), String.class).getBody();
        queueText(SUMMARY_ANSWER);

        var resp = postSummary(cid);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        var body = json(resp);
        assertThat(body.get("items")).hasSize(2);
        assertThat(body.get("items").get(0).get("original").asText()).isEqualTo("yo sabo");
        assertThat(body.get("items").get(0).get("phrase").asText()).isEqualTo("yo sé");
        assertThat(body.get("items").get(0).has("note")).isFalse();
        assertThat(body.get("items").get(1).has("original")).isFalse();
        assertThat(body.get("items").get(1).get("phrase").asText()).isEqualTo("tener mono de algo");
        assertThat(body.get("items").get(1).get("note").asText()).isEqualTo("tener muchísimas ganas de algo");
        assertThat(body.get("model").asText()).isEqualTo("opus-4-8");
        assertThat(body.get("effort").asText()).isEqualTo("low");
        assertThat(body.get("ts").asText()).isNotBlank();
        var call = gatewayCalls.get(gatewayCalls.size() - 1);
        assertThat(call.system()).isEqualTo(SPANISH.prompts().conversationSummary());
        assertThat(call.messages()).hasSize(1);
        assertThat(roles(call)).containsExactly("user");
        assertThat(textOf(call.messages().get(0)))
                .contains("Estudiante: yo sabo").contains("===CORRECCIONES===")
                .doesNotContain(SPANISH.prompts().conversationOpening());
        assertThat(Files.exists(CONV_DIR.resolve(cid + ".summary.jsonl"))).isTrue();
        assertThat(rest.getForEntity(url("/api/conversations/" + cid), String.class).getBody()).isEqualTo(before);
    }

    @Test
    void summary_withForgivingTrue_sendsForgivingSummaryClause() {
        var cid = conversationWithCorrections();
        queueText(SUMMARY_ANSWER);

        var resp = rest.postForEntity(url("/api/conversations/" + cid + "/summary"),
                Map.of("model", "opus-4-8", "forgiving", true), String.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        var call = gatewayCalls.get(gatewayCalls.size() - 1);
        assertThat(call.system()).isEqualTo(SPANISH.prompts().conversationSummary() + "\n\n"
                + SPANISH.prompts().conversationSummaryForgiving());
    }

    @Test
    void summary_withoutForgiving_sendsCurrentSummaryPrompt() {
        var cid = conversationWithCorrections();
        queueText(SUMMARY_ANSWER);

        var resp = rest.postForEntity(url("/api/conversations/" + cid + "/summary"),
                Map.of("model", "opus-4-8", "forgiving", false), String.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        var call = gatewayCalls.get(gatewayCalls.size() - 1);
        assertThat(call.system()).isEqualTo(SPANISH.prompts().conversationSummary());
    }

    @Test
    void summary_postTwice_returnsSameSummaryWithoutSecondLlmCall() {
        var cid = conversationWithCorrections();
        queueText(SUMMARY_ANSWER);
        var first = postSummary(cid);
        var calls = gatewayCalls.size();

        var second = postSummary(cid);

        assertThat(second.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(second)).isEqualTo(json(first));
        assertThat(gatewayCalls).hasSize(calls);
    }

    @Test
    void summary_get_returnsSavedSummaryOr404() {
        var cid = conversationWithCorrections();
        var missing = rest.getForEntity(url("/api/conversations/" + cid + "/summary"), String.class);
        queueText(SUMMARY_ANSWER);
        postSummary(cid);

        var found = rest.getForEntity(url("/api/conversations/" + cid + "/summary"), String.class);

        assertThat(missing.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(json(missing).get("message").asText()).isEqualTo("No summary");
        assertThat(found.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(found).get("items")).hasSize(2);
    }

    @Test
    void chat_continuingSummarizedConversation_returns409AndAppendsNothing() {
        var cid = conversationWithCorrections();
        queueText(SUMMARY_ANSWER);
        postSummary(cid);
        var before = rest.getForEntity(url("/api/conversations/" + cid), String.class).getBody();
        var calls = gatewayCalls.size();

        var resp = postChat(chatBody("una más", "opus-4-8", null, cid));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(json(resp).get("message").asText()).isEqualTo("Conversation is closed");
        assertThat(gatewayCalls).hasSize(calls);
        assertThat(rest.getForEntity(url("/api/conversations/" + cid), String.class).getBody()).isEqualTo(before);
    }

    @Test
    void summary_postOnNonConversationChat_returns400() {
        queueText("an answer");
        var cid = json(postChat(chatBody("hi", "opus-4-8", null, null))).get("conversationId").asText();

        var resp = postSummary(cid);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(Files.exists(CONV_DIR.resolve(cid + ".summary.jsonl"))).isFalse();
    }

    @Test
    void summary_postUnknownId_returns404() {
        assertThat(postSummary("deadbeefdeadbeefdeadbeefdeadbeef").getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void summary_postOtherUsersConversation_returns404() {
        queueText(CONVERSATION_OPENING);
        var cid = json(postChatAs(TOKEN_U, coachBody("spanish-conversation"))).get("conversationId").asText();

        var resp = exchangeAs(TOKEN_V, HttpMethod.POST, "/api/conversations/" + cid + "/summary",
                Map.of("model", "opus-4-8"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void summary_gatewayFails_savesNothingAndChatStaysOpen() {
        var cid = conversationWithCorrections();
        doThrow(new RuntimeException("upstream boom")).when(gateway).createMessage(any(), anyInt(), any(), any(), any());

        var resp = postSummary(cid);
        restoreGatewayAnswer();

        assertThat(resp.getStatusCode().is5xxServerError()).isTrue();
        assertThat(Files.exists(CONV_DIR.resolve(cid + ".summary.jsonl"))).isFalse();
        queueText("Sigamos.");
        assertThat(postChat(chatBody("otra", "opus-4-8", null, cid)).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void summary_answerWithNoParsableLines_savesNothingAndChatStaysOpen() {
        var cid = conversationWithCorrections();
        queueText("| original | corregido |\n|---|---|");

        var resp = postSummary(cid);

        assertThat(resp.getStatusCode().is5xxServerError()).isTrue();
        assertThat(Files.exists(CONV_DIR.resolve(cid + ".summary.jsonl"))).isFalse();
        queueText("Sigamos.");
        assertThat(postChat(chatBody("otra", "opus-4-8", null, cid)).getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void conversations_summarizedChatIsFlaggedAndSummaryFileIsNotListed() {
        var plain = startSpanishConversation();
        var cid = conversationWithCorrections();
        queueText(SUMMARY_ANSWER);
        postSummary(cid);

        var items = byConversationId(json(rest.getForEntity(url("/api/conversations"), String.class)));
        var admin = byConversationId(adminGet("/api/admin/conversations"));

        assertThat(items).containsOnlyKeys(plain, cid);
        assertThat(items.get(cid).get("summarized").asBoolean()).isTrue();
        assertThat(items.get(plain).get("summarized").asBoolean()).isFalse();
        assertThat(admin).containsOnlyKeys(plain, cid);
        assertThat(admin.get(cid).get("summarized").asBoolean()).isTrue();
        assertThat(admin.get(plain).get("summarized").asBoolean()).isFalse();
    }

    @Test
    void getConversation_summarySuffixedId_returns404() {
        var cid = conversationWithCorrections();
        queueText(SUMMARY_ANSWER);
        postSummary(cid);

        var resp = rest.getForEntity(url("/api/conversations/" + cid + ".summary"), String.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    void deleteConversation_summarized_archivesBothFilesIntoOneZip() throws IOException {
        var cid = conversationWithCorrections();
        queueText(SUMMARY_ANSWER);
        postSummary(cid);

        var resp = rest.exchange(url("/api/conversations/" + cid), HttpMethod.DELETE, null, String.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(Files.exists(CONV_DIR.resolve(cid + ".jsonl"))).isFalse();
        assertThat(Files.exists(CONV_DIR.resolve(cid + ".summary.jsonl"))).isFalse();
        assertThat(Files.exists(CONV_DIR.resolve("archive").resolve(cid + ".jsonl.gz"))).isFalse();
        try (var zf = new ZipFile(CONV_DIR.resolve("archive").resolve(cid + ".zip").toFile())) {
            assertThat(zf.stream().map(ZipEntry::getName).toList())
                    .containsExactlyInAnyOrder(cid + ".jsonl", cid + ".summary.jsonl");
        }
    }

    @Test
    void deleteAllConversations_summarized_bundleContainsSummaryEntry() throws IOException {
        var cid = conversationWithCorrections();
        queueText(SUMMARY_ANSWER);
        postSummary(cid);

        var resp = rest.exchange(url("/api/conversations"), HttpMethod.DELETE, null, String.class);

        assertThat(json(resp).get("count").asInt()).isEqualTo(1);
        assertThat(Files.exists(CONV_DIR.resolve(cid + ".summary.jsonl"))).isFalse();
        List<Path> bundles;
        try (var paths = Files.list(CONV_DIR.resolve("archive"))) {
            bundles = paths.filter(p -> p.getFileName().toString().startsWith("all-")).toList();
        }
        assertThat(bundles).hasSize(1);
        try (var zf = new ZipFile(bundles.get(0).toFile())) {
            assertThat(zf.stream().map(ZipEntry::getName).toList())
                    .containsExactlyInAnyOrder(cid + ".jsonl", cid + ".summary.jsonl");
        }
    }

    @Test
    void adminSummary_returnsUsersSummary() {
        queueText(CONVERSATION_OPENING);
        var cid = json(postChatAs(TOKEN_U, coachBody("spanish-conversation"))).get("conversationId").asText();
        queueText(SUMMARY_ANSWER);
        exchangeAs(TOKEN_U, HttpMethod.POST, "/api/conversations/" + cid + "/summary", Map.of("model", "opus-4-8"));

        var found = adminGet("/api/admin/users/" + USER_U + "/conversations/" + cid + "/summary");

        assertThat(found.get("items")).hasSize(2);
    }

    // ── English coach: the twin of Español on the shared LanguageCoach abstraction ── //

    private static void writeEnglishTopics(String... topics) throws IOException {
        var dir = Files.createDirectories(COACHES_DIR.resolve("English"));
        Files.writeString(dir.resolve("topics-b1.txt"), String.join("\n", topics), UTF_8);
    }

    /** New-English-chat body; topic omitted when null. */
    private static Map<String, Object> englishBody(String topic, String words) {
        Map<String, Object> body = chatBody(words != null ? words : "", "sonnet-4-6", null, null);
        body.put("coachType", "english");
        if (topic != null) body.put("topic", topic);
        return body;
    }

    private static final String ENGLISH_OPENING = "Hi! How's your day going?\n===TOPIC===\nGreeting";

    /** Starts an English 谈 chat whose opening reply is {@link #ENGLISH_OPENING}; returns its id. */
    private String startEnglishConversation() {
        queueText(ENGLISH_OPENING);
        return json(postChat(coachBody("english-conversation"))).get("conversationId").asText();
    }

    @Test
    void englishTopics_endpoint_returnsB1AndB2Sections() throws IOException {
        var dir = Files.createDirectories(COACHES_DIR.resolve("English"));
        Files.writeString(dir.resolve("topics-b1.txt"), "Present perfect\n\nUsed to", UTF_8);
        Files.writeString(dir.resolve("topics-b2.txt"), "Mixed conditionals", UTF_8);

        var body = json(rest.getForEntity(url("/api/coaches/english/topics"), String.class));

        assertThat(body).hasSize(2);
        assertThat(body.get(0).get("level").asText()).isEqualTo("B1");
        assertThat(body.get(0).get("topics").get(1).asText()).isEqualTo("Used to");
        assertThat(body.get(1).get("level").asText()).isEqualTo("B2");
        assertThat(body.get(1).get("topics").get(0).asText()).isEqualTo("Mixed conditionals");
    }

    @Test
    void chat_startEnglishWithTopic_persistsMetaAndSendsEnglishPersona() throws IOException {
        writeEnglishTopics("Present perfect");
        queueText("(borrow) Я вже позичив цю книжку.");

        var resp = postChat(englishBody("Present perfect", "borrow, colour"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        var cid = json(resp).get("conversationId").asText();
        var call = gatewayCalls.get(gatewayCalls.size() - 1);
        assertThat(call.system()).startsWith(ENGLISH.prompts().persona())
                .contains("Practice topic: Present perfect").doesNotContain("===VERDICT===");
        assertThat(textOf(call.messages().get(0))).contains("«Present perfect»", "borrow, colour", "Ukrainian");
        var meta = mapper.readTree(Files.readString(CONV_DIR.resolve(cid + ".meta.json")));
        assertThat(meta.get("coachType").asText()).isEqualTo("english");
        assertThat(meta.get("topic").asText()).isEqualTo("Present perfect");
        assertThat(json(resp).get("sentences")).hasSize(1);
    }

    @Test
    void conversations_englishChats_previewHasBritishFlag() throws IOException {
        writeEnglishTopics("Present perfect");
        queueText("(borrow) Я вже позичив цю книжку.");
        postChat(englishBody("Present perfect", "borrow"));
        queueText("(colour) Який твій улюблений колір?");
        postChat(englishBody(null, "colour"));

        var items = json(rest.getForEntity(url("/api/conversations"), String.class));

        var previews = new ArrayList<String>();
        items.forEach(i -> previews.add(i.get("preview").asText()));
        assertThat(previews).containsExactlyInAnyOrder("🇬🇧 English · Present perfect", "🇬🇧 English · Vocabulary");
        items.forEach(i -> assertThat(i.get("coachType").asText()).isEqualTo("english"));
    }

    @Test
    void chat_startEnglish_unknownTopic_returns400() throws IOException {
        writeEnglishTopics("Present perfect");

        var resp = postChat(englishBody("Ser y estar", "borrow"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(gatewayCalls).isEmpty();
    }

    @Test
    void chat_englishVerdicts_reportReviewsUnderEnglishProfile() throws IOException {
        writeEnglishTopics("Present perfect");
        when(noamGateway.isAvailable(any(), any())).thenReturn(true);
        queueText("(borrow) s1\n(colour) s2");
        var cid = json(postChat(englishBody("Present perfect", "borrow, colour"))).get("conversationId").asText();
        assertThat(gatewayCalls.get(0).system()).contains("===VERDICT===");

        when(noamGateway.createLexemes(any(), any())).thenReturn(List.of("lex-borrow", "lex-colour"));
        queueText("Good job.\n\n===VERDICT===\n(borrow) CORRECT\n(colour) INCORRECT");
        var resp = json(postChat(chatBody("My translations.", "sonnet-4-6", null, cid)));

        assertThat(resp.get("answer").asText()).isEqualTo("Good job.");
        verify(noamGateway).createLexemes(ENGLISH, List.of(
                new LexemeDraft("borrow", null), new LexemeDraft("colour", null)));
        verify(noamGateway).recordReview(eq(LEGACY), eq(ENGLISH), eq("lex-borrow"), eq("GOOD"));
        verify(noamGateway).recordReview(eq(LEGACY), eq(ENGLISH), eq("lex-colour"), eq("AGAIN"));
    }

    @Test
    void englishWordsTranslate_variantSyntax_splitsIntoPromptAnswerAndVariant() {
        when(noamGateway.isAvailable(any(), any())).thenReturn(true);
        when(noamGateway.createLexemes(any(), any())).thenReturn(List.of("lex-colour", "lex-borrow"));
        queueText("(colour | color) колір\n(borrow) позичати");

        var resp = rest.postForEntity(url("/api/english/words/translate"),
                Map.of("words", "colour, borrow"), String.class);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        var answerByPrompt = new HashMap<String, String>();
        json(resp).get("items").forEach(i -> answerByPrompt.put(i.get("prompt").asText(), i.get("answer").asText()));
        assertThat(answerByPrompt).containsExactlyInAnyOrderEntriesOf(Map.of("колір", "colour", "позичати", "borrow"));
        assertThat(gatewayCalls.get(0).system()).isEqualTo(ENGLISH.prompts().wordTranslate());
        verify(noamGateway).createLexemes(ENGLISH, List.of(
                new LexemeDraft("colour", "колір"), new LexemeDraft("borrow", "позичати")));
    }

    @Test
    void englishWordsTranslate_typedVariant_keepsTypedSpellingAsAnswer() {
        queueText("(colour | color) колір");

        var resp = rest.postForEntity(url("/api/english/words/translate"), Map.of("words", "color"), String.class);

        assertThat(json(resp).get("items").get(0).get("answer").asText()).isEqualTo("color");
    }

    @Test
    void englishWordsCheck_variantSpelling_gradedCorrect() {
        queueText("(colour | color) колір");
        var setId = json(rest.postForEntity(url("/api/english/words/translate"),
                Map.of("words", "colour"), String.class)).get("setId").asText();

        var resp = json(rest.postForEntity(url("/api/english/words/check"),
                Map.of("setId", setId, "answers", List.of("color"), "hintsUsed", List.of(false)), String.class));

        assertThat(resp.get("results").get(0).get("correct").asBoolean()).isTrue();
        assertThat(resp.get("results").get(0).get("answer").asText()).isEqualTo("colour");
    }

    @Test
    void englishWordsSeed_mintsSetFromTermsAndGlosses_reviewsUnderEnglishProfile() {
        var items = List.of(Map.<String, Object>of("lexemeId", "lex-1", "term", "borrow", "gloss", "позичати"));
        var seed = json(rest.postForEntity(url("/api/english/words/seed"), Map.of("items", items), String.class));
        assertThat(seed.get("items").get(0).get("prompt").asText()).isEqualTo("позичати");
        assertThat(seed.get("items").get(0).get("answer").asText()).isEqualTo("borrow");

        rest.postForEntity(url("/api/english/words/check"), Map.of("setId", seed.get("setId").asText(),
                "answers", List.of("borrow"), "hintsUsed", List.of(false)), String.class);

        verify(noamGateway).recordReview(eq(LEGACY), eq(ENGLISH), eq("lex-1"), eq("GOOD"));
        verifyNoInteractions(gateway);
    }

    @Test
    void lexemeStates_languageEn_forwardsWithEnglishProfile() {
        var body = Map.of("lexemeIds", List.of("id1"), "state", "KNOWN", "language", "en");

        var response = rest.postForEntity(url("/api/noam/lexeme-states"), body, String.class);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.NO_CONTENT);
        verify(noamGateway).setLexemeStates(eq(LEGACY), eq(ENGLISH), eq(List.of("id1")), eq("KNOWN"));
    }

    @Test
    void chat_startEnglishConversation_opensWithEnglishPersona() {
        queueText(ENGLISH_OPENING);

        var resp = postChat(coachBody("english-conversation"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(resp).get("answer").asText()).isEqualTo("Hi! How's your day going?");
        assertThat(json(resp).get("corrections")).isEmpty();
        var call = gatewayCalls.get(0);
        assertThat(call.system()).isEqualTo(ENGLISH.prompts().conversationPersona());
        assertThat(textOf(call.messages().get(0))).isEqualTo("Start the conversation.");
        assertThat(firstPreview()).isEqualTo("🇬🇧 Conversation");
    }

    @Test
    void chat_englishConversationReplies_parseCorrectionsAndCaptureTopic() {
        var cid = startEnglishConversation();
        var first = converse(cid, "Yesterday I have went to work",
                "Nice! How long does it take?\n===CORRECTIONS===\n"
                        + "I have went → I went — past simple with yesterday\n===TOPIC===\nCommuting");
        converse(cid, "One hour", "Long!\n===TOPIC===\nCommuting");
        assertThat(firstPreview()).isEqualTo("🇬🇧 Conversation");

        converse(cid, "By train", "Comfortable?\n===TOPIC===\nCommuting");

        assertThat(first.get("answer").asText()).isEqualTo("Nice! How long does it take?");
        assertThat(first.get("corrections").get(0).get("original").asText()).isEqualTo("I have went");
        assertThat(first.get("corrections").get(0).get("corrected").asText()).isEqualTo("I went");
        assertThat(firstPreview()).isEqualTo("🇬🇧 🎤 Commuting");
    }

    @Test
    void chat_englishConversationTurnWithForgivingTrue_sendsForgivingClauseInSystemPrompt() {
        var cid = startEnglishConversation();

        converseForgiving(cid, "I have went", true, "Ok.\n===TOPIC===\nWork");

        var call = gatewayCalls.get(gatewayCalls.size() - 1);
        assertThat(call.system()).isEqualTo(ENGLISH.prompts().conversationPersona() + "\n\n"
                + ENGLISH.prompts().conversationForgiving());
    }

    @Test
    void chat_englishConversationTurnWithoutForgiving_sendsPlainPersona() {
        var cid = startEnglishConversation();

        converse(cid, "I have went", "Ok.\n===TOPIC===\nWork");

        var call = gatewayCalls.get(gatewayCalls.size() - 1);
        assertThat(call.system()).isEqualTo(ENGLISH.prompts().conversationPersona());
    }

    @Test
    void summary_englishConversationWithForgivingTrue_sendsEnglishForgivingSummaryClause() {
        var cid = startEnglishConversation();
        converse(cid, "I have went", "Ok.\n===CORRECTIONS===\nI have went → I went — past simple\n===TOPIC===\nWork");
        queueText("I have went → I went");

        rest.postForEntity(url("/api/conversations/" + cid + "/summary"), Map.of("forgiving", true), String.class);

        var call = gatewayCalls.get(gatewayCalls.size() - 1);
        assertThat(call.system()).isEqualTo(ENGLISH.prompts().conversationSummary() + "\n\n"
                + ENGLISH.prompts().conversationSummaryForgiving());
    }

    @Test
    void summary_englishConversation_usesEnglishPromptAndLabels() {
        var cid = startEnglishConversation();
        converse(cid, "I have went", "Ok.\n===CORRECTIONS===\nI have went → I went — past simple\n===TOPIC===\nWork");
        queueText("I have went → I went");

        var resp = postSummary(cid);

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(resp).get("items").get(0).get("phrase").asText()).isEqualTo("I went");
        var call = gatewayCalls.get(gatewayCalls.size() - 1);
        assertThat(call.system()).isEqualTo(ENGLISH.prompts().conversationSummary());
        assertThat(textOf(call.messages().get(0))).contains("Student: I have went", "Tutor: Ok.")
                .doesNotContain("Start the conversation.");
    }

    // ── Start gate: a signed-in caller whose noam profile is confirmed absent can't start a chat ── //

    @Test
    void chat_startEnglish_tokenCallerProfileAbsent_returns403AndLeavesNothing() throws IOException {
        writeEnglishTopics("Present perfect");
        when(noamGateway.profileStatus(new NoamCaller.Token(TOKEN_U), ENGLISH))
                .thenReturn(ProfileStatus.ABSENT);

        var practice = postChatAs(TOKEN_U, englishBody("Present perfect", "borrow"));
        var conversation = postChatAs(TOKEN_U, coachBody("english-conversation"));

        assertThat(practice.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(json(practice).get("message").asText()).isEqualTo("No English study profile in noam");
        assertThat(conversation.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(gatewayCalls).isEmpty();
        assertThat(fileNames(userDir(USER_U))).allMatch(name -> name.equals("user.json"));
    }

    @Test
    void chat_startEnglish_tokenCallerProfileUnknown_allowed() throws IOException {
        writeEnglishTopics("Present perfect");
        when(noamGateway.profileStatus(any(), any())).thenReturn(ProfileStatus.UNKNOWN);
        queueText("(borrow) s1");

        var resp = postChatAs(TOKEN_U, englishBody("Present perfect", "borrow"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void chat_startEnglish_legacyCaller_neverGated() throws IOException {
        writeEnglishTopics("Present perfect");
        when(noamGateway.profileStatus(any(), any())).thenReturn(ProfileStatus.ABSENT);
        queueText("(borrow) s1");

        var resp = postChat(englishBody("Present perfect", "borrow"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void chat_continueEnglish_tokenCallerProfileAbsent_allowed() throws IOException {
        writeEnglishTopics("Present perfect");
        queueText("(borrow) s1");
        var cid = json(postChatAs(TOKEN_U, englishBody("Present perfect", "borrow"))).get("conversationId").asText();
        when(noamGateway.profileStatus(any(), any())).thenReturn(ProfileStatus.ABSENT);
        queueText("Good.");

        var resp = postChatAs(TOKEN_U, chatBody("My translation.", "sonnet-4-6", null, cid));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
    }

    @Test
    void chat_startSpanish_tokenCallerProfileAbsent_returns403() throws IOException {
        writeSpanishTopics("Ser y estar");
        when(noamGateway.profileStatus(new NoamCaller.Token(TOKEN_U), SPANISH)).thenReturn(ProfileStatus.ABSENT);

        var resp = postChatAs(TOKEN_U, spanishBody("Ser y estar", "caber"));

        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(json(resp).get("message").asText()).isEqualTo("No Español study profile in noam");
    }

    private void restoreGatewayAnswer() {
        doAnswer(inv -> {
            gatewayCalls.add(new GatewayCall(
                inv.getArgument(0), inv.getArgument(1), inv.getArgument(2),
                List.copyOf(inv.getArgument(3)), Map.copyOf(inv.getArgument(4))));
            return pendingResponses.isEmpty()
                ? List.of(new AnthropicBlock("text", "(no scripted response)"))
                : pendingResponses.poll();
        }).when(gateway).createMessage(any(), anyInt(), any(), any(), any());
    }
}
