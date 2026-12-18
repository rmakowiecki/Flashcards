package com.rossomak.flashcards.core.data.model

/** `users/{uid}/usage/voiceGrading`: answers counted on [day] (UTC, `YYYY-MM-DD`) against [limit]. */
data class DailyVoiceLimitCounterDto(
    val day: String,
    val count: Long,
    val limit: Long,
)
