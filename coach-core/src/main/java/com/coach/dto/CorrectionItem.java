package com.coach.dto;

/** One written correction of the user's last message in a 谈 conversation; {@code explanation} may be null. */
public record CorrectionItem(String original, String corrected, String explanation) { }
