package com.coach.web.dto;

import com.coach.model.ModelKey;

/** Request body for {@code POST /api/{language}/words/translate}. */
public record WordTranslateRequest(String words, ModelKey model, String effort) {}
