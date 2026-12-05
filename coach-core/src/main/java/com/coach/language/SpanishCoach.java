package com.coach.language;

import org.springframework.stereotype.Component;

/** The Español coach: all shared behaviour, driven by {@link LanguageProfile#SPANISH}. */
@Component
public class SpanishCoach implements LanguageCoach {

    @Override
    public LanguageProfile profile() {
        return LanguageProfile.SPANISH;
    }
}
