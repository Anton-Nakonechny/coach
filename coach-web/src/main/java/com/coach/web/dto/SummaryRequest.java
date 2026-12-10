package com.coach.web.dto;

import com.coach.model.ModelKey;

/**
 * Optional body of {@code POST /api/conversations/{id}/summary}: {@code model} and {@code effort}
 * fall back to defaults; {@code forgiving} (null → false) asks for the 😌 forgiving summary.
 */
public record SummaryRequest(ModelKey model, String effort, Boolean forgiving) { }
