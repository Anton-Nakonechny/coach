package com.coach.web.dto;

import java.util.List;

import com.coach.dto.CorrectionItem;
import com.coach.dto.QuizQuestion;
import com.coach.dto.SentenceItem;
import com.coach.model.ModelKey;

/**
 * One stored message as returned by the history endpoint. {@code corrections} is set (possibly
 * empty) only on a 谈 spoken-conversation assistant turn, null everywhere else.
 */
public record MessageItem(
        Role role,
        String content,
        ModelKey model,
        String effort,
        List<AttachmentMeta> attachments,
        List<SentenceItem> sentences,
        QuizQuestion question,
        List<CorrectionItem> corrections
) {
    public MessageItem withSentences(List<SentenceItem> s) {
        return new MessageItem(role, content, model, effort, attachments, s, question, corrections);
    }

    public MessageItem withQuestion(QuizQuestion q) {
        return new MessageItem(role, content, model, effort, attachments, sentences, q, corrections);
    }

    /** A 谈 assistant turn as displayed: the spoken text in place of the raw reply, plus its corrections. */
    public MessageItem withCorrections(String spokenText, List<CorrectionItem> c) {
        return new MessageItem(role, spokenText, model, effort, attachments, sentences, question, c);
    }
}
