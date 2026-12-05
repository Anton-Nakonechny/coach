package com.coach.web.dto;

/**
 * One client-supplied word for {@code POST /api/{language}/words/seed}: the study-language
 * {@code term} and its reference-language {@code gloss}. {@code lexemeId} is the noam lexeme
 * this word came from; blank/absent means no grade will be reported for it.
 */
public record SeedItem(String lexemeId, String term, String gloss) { }
