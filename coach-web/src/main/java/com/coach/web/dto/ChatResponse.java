package com.coach.web.dto;

import java.util.List;

import com.coach.dto.CorrectionItem;
import com.coach.dto.QuizQuestion;
import com.coach.dto.SentenceItem;
import com.coach.model.ModelKey;

/**
 * Response for a completed chat turn. {@code corrections} is a list (possibly empty) for a
 * 谈 spoken-conversation reply and null for every other coach.
 */
public record ChatResponse(
        String answer,
        ModelKey model,
        String conversationId,
        List<SentenceItem> sentences,
        QuizQuestion question,
        List<CorrectionItem> corrections
) { }
