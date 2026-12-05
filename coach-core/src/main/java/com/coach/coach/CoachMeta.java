package com.coach.coach;

import com.coach.language.LanguageProfile;
import com.coach.model.CoachType;

/** Per-conversation coach selection, persisted as a {@code <id>.meta.json} sidecar. */
public record CoachMeta(CoachType coachType, String promptFile, String topic) {

    /**
     * Reserved System Design topic id for the Fundamentals drill. The drill is not a case
     * file, so its meta carries this as {@code topic} with a null {@code promptFile}.
     */
    public static final String SYSTEM_DESIGN_DRILL_TOPIC = "Fundamentals drill";

    /** Whether this is a System Design Fundamentals-drill chat (as opposed to a case interview). */
    public boolean isSystemDesignDrill() {
        return coachType == CoachType.SYSTEM_DESIGN && SYSTEM_DESIGN_DRILL_TOPIC.equals(topic);
    }

    /** Sidebar label: a language shows its flag and topic; COO shows the scenario filename; Claude Architect shows the stem; System Design shows the case or the drill. */
    public String preview() {
        var language = LanguageProfile.forType(coachType);
        if (language.isPresent()) return languagePreview(language.get());
        String stem = promptFile != null ? promptFile.replaceFirst("(?i)\\.md$", "") : "";
        String suffix = switch (coachType) {
            case CLAUDE_ARCHITECT -> stem;
            // The numeric sort prefix (e.g. "01 ") must never reach the screen.
            case JAVA -> stem.replaceFirst("^\\d{2} ", "");
            // A Fundamentals-drill chat has no case file: its topic is the label.
            case SYSTEM_DESIGN -> isSystemDesignDrill() ? topic : stem.replaceFirst("^\\d{2} ", "");
            default -> stem.replaceFirst("^\\d+-", "").replace('-', ' ');
        };
        return coachType.shortLabel() + " · " + suffix;
    }

    /**
     * {@code 🇪🇸 Español · <topic>} for 語 ({@code · Vocabulario} for a topic-less 字-seeded chat);
     * 谈 has no "label · suffix" shape: a flag caption until its topic is captured, then {@code 🇪🇸 🎤 <topic>}.
     */
    private String languagePreview(LanguageProfile language) {
        var noTopic = topic == null || topic.isBlank();
        if (coachType == language.conversationType())
            return language.flag() + " " + (noTopic ? language.conversationLabel() : "🎤 " + topic);
        return language.flag() + " " + language.label() + " · " + (noTopic ? language.vocabularyLabel() : topic);
    }
}
