package com.coach.word;

import java.util.List;

/**
 * One 字 quiz word: the {@code prompt} shown (a reference-language gloss) and the study-language
 * {@code target} the student must type. {@code variants} are other accepted spellings (empty when
 * only {@code target} counts). {@code lexemeId} is the noam lexeme, or null when unknown.
 */
public record WordPair(String prompt, String target, List<String> variants, String lexemeId) {

    public WordPair {
        variants = variants == null ? List.of() : List.copyOf(variants);
    }
}
