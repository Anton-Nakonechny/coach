package com.coach.web;

import com.coach.coach.InvalidRequestException;
import com.coach.config.AppConfig;
import com.coach.language.LanguageCoaches;
import com.coach.noam.NoamCaller;
import com.coach.noam.NoamGateway;
import com.coach.web.dto.LexemeStatesRequest;
import com.coach.web.dto.NoamConfigResponse;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Set;

/**
 * Browser-facing configuration for the noam vocabulary platform, plus the
 * write-back route for marking lexeme states. The noam user id stays server-side
 * (used only for anonymous write-backs, via {@link NoamGateway}) and is never returned here;
 * signed-in callers' writes relay their own Bearer token instead.
 */
@RestController
@RequestMapping("/api/noam")
public class NoamController {

    private static final Set<String> VALID_STATES = Set.of("KNOWN", "IGNORED", "NEW");

    /** The study language of a lexeme-states request that names none. */
    private static final String DEFAULT_LANGUAGE = "es";

    private final AppConfig config;
    private final NoamGateway noamGateway;
    private final LanguageCoaches languageCoaches;

    public NoamController(AppConfig config, NoamGateway noamGateway, LanguageCoaches languageCoaches) {
        this.config = config;
        this.noamGateway = noamGateway;
        this.languageCoaches = languageCoaches;
    }

    /** Every language coach's study language plus every configured one, each with its legacy profile id. */
    @GetMapping("/config")
    public NoamConfigResponse config() {
        var noam = config.noam();
        var profiles = new LinkedHashMap<String, String>();
        languageCoaches.all().forEach(c -> profiles.put(c.profile().studyLang(), ""));
        noam.languageCodes().forEach(code -> profiles.put(code, ""));
        profiles.replaceAll((code, blank) -> noam.profileIdFor(code));
        return new NoamConfigResponse(noam.baseUrl(), profiles);
    }

    @PostMapping("/lexeme-states")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void lexemeStates(@RequestBody LexemeStatesRequest request, NoamCaller caller) {
        if (request.state() == null || !VALID_STATES.contains(request.state()))
            throw new InvalidRequestException("state must be one of KNOWN, IGNORED, NEW");
        var code = request.language() == null || request.language().isBlank() ? DEFAULT_LANGUAGE : request.language();
        var coach = languageCoaches.forStudyLang(code)
                .orElseThrow(() -> new InvalidRequestException("Unknown language: " + code));
        var lexemeIds = request.lexemeIds();
        if (lexemeIds == null || lexemeIds.isEmpty()) return;
        noamGateway.setLexemeStates(caller, coach.profile(), lexemeIds, request.state());
    }
}
