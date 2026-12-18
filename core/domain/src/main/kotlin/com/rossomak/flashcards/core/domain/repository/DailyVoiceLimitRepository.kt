package com.rossomak.flashcards.core.domain.repository

import com.rossomak.flashcards.core.domain.model.DailyVoiceLimitCounter

/** The signed-in User's Daily Voice Limit counter, read-only. The server alone counts answers against it. */
interface DailyVoiceLimitRepository {

    /**
     * The server's counter, never the cache. Null when the User has none or no one is signed in.
     * Fails when the counter could not be read in time.
     */
    suspend fun getDailyVoiceLimitCounter(): Result<DailyVoiceLimitCounter?>
}
