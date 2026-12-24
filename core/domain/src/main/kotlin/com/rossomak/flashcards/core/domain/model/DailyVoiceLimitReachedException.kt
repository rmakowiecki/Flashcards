package com.rossomak.flashcards.core.domain.model

/** The voice grading backend refused an answer because the User reached today's Daily Voice Limit. */
class DailyVoiceLimitReachedException(cause: Throwable? = null) :
    Exception("Voice grading rejected: daily voice limit reached", cause)
