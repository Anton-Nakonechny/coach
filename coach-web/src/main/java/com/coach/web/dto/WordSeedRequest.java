package com.coach.web.dto;

import java.util.List;

/** Request body for {@code POST /api/{language}/words/seed}. */
public record WordSeedRequest(List<SeedItem> items) {}
