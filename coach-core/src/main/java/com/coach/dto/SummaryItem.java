package com.coach.dto;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * One line of a 谈 conversation summary. A correction has {@code original} and {@code phrase}
 * (the corrected form) and no {@code note}; an expression has {@code phrase} and {@code note}
 * (its meaning) and no {@code original}. An absent component is omitted from the JSON.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SummaryItem(String original, String phrase, String note) { }
