package com.coach.language;

import org.springframework.stereotype.Component;

/** The English coach (Ukrainian → English): all shared behaviour, driven by {@link LanguageProfile#ENGLISH}. */
@Component
public class EnglishCoach implements LanguageCoach {

    @Override
    public LanguageProfile profile() {
        return LanguageProfile.ENGLISH;
    }
}
