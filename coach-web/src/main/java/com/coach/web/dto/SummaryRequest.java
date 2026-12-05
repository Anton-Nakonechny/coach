package com.coach.web.dto;

import com.coach.model.ModelKey;

/** Optional body of {@code POST /api/conversations/{id}/summary}: both fields fall back to defaults. */
public record SummaryRequest(ModelKey model, String effort) { }
