package com.coach.noam;

/** Whether noam holds a caller's study profile for one language, per {@link NoamGateway#profileStatus}. */
public enum ProfileStatus {
    /** noam confirmed it: side-effects for that language can work. */
    PRESENT,
    /** noam answered and has no such profile. */
    ABSENT,
    /** noam is unconfigured, unreachable or gave no usable answer. */
    UNKNOWN
}
