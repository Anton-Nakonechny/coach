package com.coach.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Application configuration bound from {@code coach.*} properties.
 *
 * @param anthropicApiKey  Anthropic API key (from {@code ANTHROPIC_API_KEY}); blank in tests.
 * @param maxTokens        non-streaming output cap (kept under SDK HTTP timeouts).
 * @param conversationsDir directory holding per-conversation JSONL files.
 * @param coachesDir       root folder of coach scenario prompts (one subfolder per coach).
 * @param requestTimeout   maximum time for a complete Anthropic API call; generous for image reviews.
 * @param upload           file-attachment limits.
 * @param docs             official-documentation grounding settings.
 * @param noam             noam vocabulary-platform integration.
 * @param admin            access to the cross-user {@code /api/admin/**} routes.
 */
@ConfigurationProperties(prefix = "coach")
public record AppConfig(
        String anthropicApiKey,
        int maxTokens,
        String conversationsDir,
        String coachesDir,
        Duration requestTimeout,
        Upload upload,
        Docs docs,
        @DefaultValue Noam noam,
        @DefaultValue Admin admin
) {

    /**
     * Official-doc grounding settings (bound from {@code coach.docs.*}).
     *
     * @param cacheDir directory holding fetched doc-page snapshots (gitignored).
     * @param ttl      snapshot freshness window before a refetch.
     * @param maxChars cap on the total documentation section appended to a system prompt.
     */
    public record Docs(
            String cacheDir,
            Duration ttl,
            int maxChars
    ) { }

    /**
     * Attachment limits (bound from {@code coach.upload.*}).
     *
     * @param maxFileSizeBytes       per-file cap (also per extracted zip entry).
     * @param maxFilesPerMessage     cap on total attachments after zip expansion.
     * @param maxZipEntries          cap on entries in a single zip.
     * @param maxTotalExtractedBytes cap on total uncompressed bytes per zip (bomb defense).
     * @param allowedMimeTypes       accepted attachment MIME types.
     */
    public record Upload(
            long maxFileSizeBytes,
            int maxFilesPerMessage,
            int maxZipEntries,
            long maxTotalExtractedBytes,
            List<String> allowedMimeTypes
    ) { }

    /**
     * noam vocabulary-platform integration (bound from {@code coach.noam.*}). The ids are used only
     * for anonymous callers (signed-in ones act on their own noam data through their token).
     *
     * @param baseUrl   root of the noam REST API, e.g. http://localhost:8080/api/v1.
     * @param profileId the {@code es} study profile, the fallback for {@code languages.es.profile-id}.
     * @param userId    the {@code es} owning user, the fallback for {@code languages.es.user-id};
     *                  used only for server-side write-backs, never sent to the browser.
     * @param languages per noam study-language code ({@code es}, {@code en}): its legacy ids.
     */
    public record Noam(
            @DefaultValue("") String baseUrl,
            @DefaultValue("") String profileId,
            @DefaultValue("") String userId,
            Map<String, Language> languages
    ) {

        /** The {@code es} fallback to the flat ids keeps pre-{@code languages} yml files working. */
        private static final String FALLBACK_LANGUAGE = "es";

        public Noam {
            languages = languages == null ? Map.of() : Map.copyOf(languages);
        }

        /** The legacy study-profile id of {@code studyLang}; blank when none is configured. */
        public String profileIdFor(String studyLang) {
            var language = languages.get(studyLang);
            var id = language == null ? "" : language.profileId();
            return id.isBlank() && FALLBACK_LANGUAGE.equals(studyLang) ? profileId : id;
        }

        /** The legacy noam user id writing {@code studyLang}'s reviews and states; blank when none is configured. */
        public String userIdFor(String studyLang) {
            var language = languages.get(studyLang);
            var id = language == null ? "" : language.userId();
            return id.isBlank() && FALLBACK_LANGUAGE.equals(studyLang) ? userId : id;
        }

        /** Every study-language code with a legacy id: {@code es} (the flat fallback) plus each configured one. */
        public List<String> languageCodes() {
            return Stream.concat(Stream.of(FALLBACK_LANGUAGE), languages.keySet().stream().sorted())
                    .distinct()
                    .toList();
        }

        /**
         * One study language's legacy ids (bound from {@code coach.noam.languages.<code>.*}).
         *
         * @param profileId its noam study profile.
         * @param userId    the noam user owning that profile.
         */
        public record Language(
                @DefaultValue("") String profileId,
                @DefaultValue("") String userId
        ) { }
    }

    /**
     * Cross-user admin view (bound from {@code coach.admin.*}).
     *
     * @param anonymousAccess true: anyone may call {@code /api/admin/**}, signed in or not;
     *                        false: only a Bearer token whose user has the ADMIN role.
     */
    public record Admin(
            @DefaultValue("true") boolean anonymousAccess
    ) { }
}
