package com.coach.web.dto;

import java.util.Map;

/**
 * Response body for {@code GET /api/noam/config}: noam's base URL and the legacy study-profile id
 * per study-language code ({@code es}, {@code en}; blank when unconfigured). Deliberately excludes
 * the noam user ids, which are used only for server-side write-backs.
 */
public record NoamConfigResponse(String baseUrl, Map<String, String> profiles) { }
