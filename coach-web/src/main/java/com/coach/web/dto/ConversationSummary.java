package com.coach.web.dto;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonInclude;

import com.coach.dto.SummaryItem;

/** The persisted summary of a 谈 conversation: its phrase lines plus how and when it was made. */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ConversationSummary(List<SummaryItem> items, String model, String effort, String ts) { }
