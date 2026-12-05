package com.coach.web.dto;

/**
 * One item in a translate/seed response: the reference-language {@code prompt}, a masked hint,
 * and the full study-language {@code answer} (revealed client-side when the user clicks the hint icon).
 */
public record WordPrompt(String prompt, String hint, String answer) { }
