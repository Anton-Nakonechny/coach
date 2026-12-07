package com.coach.web.dto;

/**
 * One graded entry in a check response: the prompt, the revealed answer, correctness, and
 * whether the full hint was used. Tri-state (client-derived): green = correct && !fullHint,
 * yellow = correct && fullHint, red = !correct.
 */
public record WordResult(String prompt, String answer, boolean correct, boolean fullHint) { }
