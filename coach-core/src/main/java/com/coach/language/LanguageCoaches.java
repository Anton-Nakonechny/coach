package com.coach.language;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import org.springframework.stereotype.Component;

import com.coach.config.AppConfig;
import com.coach.model.CoachType;

/** Registry of the {@link LanguageCoach} beans, looked up by coach type, URL key or noam language code. */
@Component
public class LanguageCoaches {

    private final Path coachesDir;
    private final List<LanguageCoach> coaches;

    public LanguageCoaches(AppConfig config, List<LanguageCoach> coaches) {
        this.coachesDir = Path.of(config.coachesDir());
        this.coaches = List.copyOf(coaches);
    }

    /** Root folder of the coach prompts, which {@link LanguageCoach#start} and {@link LanguageCoach#topics} read. */
    public Path coachesDir() {
        return coachesDir;
    }

    /** The coach owning {@code type} as its 語 or 谈 coach type. */
    public Optional<LanguageCoach> forType(CoachType type) {
        return coaches.stream().filter(c -> c.profile().owns(type)).findFirst();
    }

    /** The coach with URL key {@code key}, e.g. {@code spanish}. */
    public Optional<LanguageCoach> forKey(String key) {
        return coaches.stream().filter(c -> c.profile().key().equals(key)).findFirst();
    }

    /** The coach studying noam language {@code studyLang}, e.g. {@code es}. */
    public Optional<LanguageCoach> forStudyLang(String studyLang) {
        return coaches.stream().filter(c -> c.profile().studyLang().equals(studyLang)).findFirst();
    }

    /** Every language coach. */
    public List<LanguageCoach> all() {
        return coaches;
    }
}
