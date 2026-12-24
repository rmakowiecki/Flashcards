package com.rossomak.flashcards.core.domain.model

import java.time.LocalDate

/** The server's count of a User's voice-graded answers on one UTC [day], and the [limit] they were counted against. */
data class DailyVoiceLimitCounter(
    val day: LocalDate,
    val count: Long,
    val limit: Long,
) {

    /** A counter from another day counts as nothing used on [today]. */
    fun isLimitReachedOn(today: LocalDate): Boolean = day == today && count >= limit
}
