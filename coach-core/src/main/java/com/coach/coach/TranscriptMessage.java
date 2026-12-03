package com.coach.coach;

/** A stored chat message reduced to what {@link CoachService#conversationTranscript} needs; role is "user" or "assistant". */
public record TranscriptMessage(String role, String content) { }
