package com.coach.store;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import java.util.zip.ZipFile;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import com.fasterxml.jackson.databind.ObjectMapper;

import com.coach.anthropic.SdkFileUploadGateway;
import com.coach.dto.SummaryItem;
import com.coach.web.dto.ConversationItem;
import com.coach.web.dto.ConversationSummary;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConversationFolderSummaryTest {

    private static final ConversationSummary SUMMARY = new ConversationSummary(
            List.of(new SummaryItem("la cantidad calorías", "la cantidad de calorías", null),
                    new SummaryItem(null, "tener mono de algo", "tener muchísimas ganas de algo")),
            "sonnet-5-5", "low", "2026-01-01T00:00:00Z");

    @TempDir
    Path dir;

    ConversationFolder folder;

    @BeforeEach
    void setUp() {
        folder = new ConversationFolder(dir, new ObjectMapper(), Mockito.mock(SdkFileUploadGateway.class));
    }

    private void chat(String id) {
        folder.appendMessage(id, "user", "hola", "sonnet-5-5", "low");
    }

    @Test
    void saveSummary_thenSummary_roundTrips() {
        chat("abc");
        folder.saveSummary("abc", SUMMARY);
        assertEquals(SUMMARY, folder.summary("abc").orElseThrow());
        assertTrue(Files.exists(folder.summaryPath("abc")));
        assertEquals("abc.summary.jsonl", folder.summaryPath("abc").getFileName().toString());
    }

    @Test
    void saveSummary_nullFields_areOmittedFromFile() throws IOException {
        chat("abc");
        var summary = new ConversationSummary(SUMMARY.items(), "sonnet-5-5", null, "2026-01-01T00:00:00Z");
        folder.saveSummary("abc", summary);
        assertFalse(Files.readString(folder.summaryPath("abc")).contains("null"));
        assertEquals(summary, folder.summary("abc").orElseThrow());
    }

    @Test
    void summary_legacyFileWithExplicitNulls_stillReads() throws IOException {
        chat("abc");
        Files.writeString(folder.summaryPath("abc"),
                "{\"items\":[{\"original\":\"la cantidad calorías\",\"phrase\":\"la cantidad de calorías\",\"note\":null},"
                        + "{\"original\":null,\"phrase\":\"tener mono de algo\",\"note\":\"tener muchísimas ganas de algo\"}],"
                        + "\"model\":\"sonnet-5-5\",\"effort\":null,\"ts\":\"2026-01-01T00:00:00Z\"}\n");
        var expected = new ConversationSummary(SUMMARY.items(), "sonnet-5-5", null, "2026-01-01T00:00:00Z");
        assertEquals(expected, folder.summary("abc").orElseThrow());
    }

    @Test
    void summary_whenNone_isEmptyAndHasSummaryFalse() {
        chat("abc");
        assertTrue(folder.summary("abc").isEmpty());
        assertFalse(folder.hasSummary("abc"));
    }

    @Test
    void hasSummary_afterSave_isTrue() {
        chat("abc");
        folder.saveSummary("abc", SUMMARY);
        assertTrue(folder.hasSummary("abc"));
    }

    @Test
    void summaryPath_withTraversal_staysInsideFolder() {
        assertEquals(dir, folder.summaryPath("../../etc/passwd").getParent());
    }

    @Test
    void listConversations_excludesSummaryFileAndFlagsSummarized() {
        chat("abc");
        chat("def");
        folder.saveSummary("abc", SUMMARY);
        var items = folder.listConversations();
        assertEquals(Set.of("abc", "def"), ids(items));
        assertTrue(item(items, "abc").summarized());
        assertFalse(item(items, "def").summarized());
    }

    @Test
    void exists_withSummaryId_isFalse() {
        chat("abc");
        folder.saveSummary("abc", SUMMARY);
        assertFalse(folder.exists("abc.summary"));
        assertTrue(folder.loadMessages("abc.summary").isEmpty());
    }

    @Test
    void archiveConversation_withoutSummary_writesGzip() {
        chat("abc");
        assertTrue(folder.archiveConversation("abc"));
        assertTrue(Files.exists(dir.resolve("archive/abc.jsonl.gz")));
    }

    @Test
    void archiveConversation_withSummary_writesSingleZipWithBothEntries() throws IOException {
        chat("abc");
        folder.saveSummary("abc", SUMMARY);
        assertTrue(folder.archiveConversation("abc"));
        assertFalse(Files.exists(dir.resolve("archive/abc.jsonl.gz")));
        assertEquals(Set.of("abc.jsonl", "abc.summary.jsonl"), zipEntries(dir.resolve("archive/abc.zip")));
        assertFalse(Files.exists(dir.resolve("abc.jsonl")));
        assertFalse(Files.exists(dir.resolve("abc.summary.jsonl")));
    }

    @Test
    void archiveAllConversations_includesSummaryEntryAndDeletesIt() throws IOException {
        chat("abc");
        chat("def");
        folder.saveSummary("abc", SUMMARY);
        assertEquals(2, folder.archiveAllConversations());
        try (Stream<Path> zips = Files.list(dir.resolve("archive"))) {
            var bundle = zips.filter(p -> p.toString().endsWith(".zip")).findFirst().orElseThrow();
            assertEquals(Set.of("abc.jsonl", "abc.summary.jsonl", "def.jsonl"), zipEntries(bundle));
        }
        assertFalse(Files.exists(dir.resolve("abc.summary.jsonl")));
    }

    private static ConversationItem item(List<ConversationItem> items, String id) {
        return items.stream().filter(i -> i.conversationId().equals(id)).findFirst().orElseThrow();
    }

    private static Set<String> ids(List<ConversationItem> items) {
        var out = new HashSet<String>();
        for (var i : items) out.add(i.conversationId());
        return out;
    }

    private static Set<String> zipEntries(Path zip) throws IOException {
        var names = new HashSet<String>();
        try (var z = new ZipFile(zip.toFile())) {
            var entries = z.entries();
            while (entries.hasMoreElements()) names.add(entries.nextElement().getName());
        }
        return names;
    }
}
