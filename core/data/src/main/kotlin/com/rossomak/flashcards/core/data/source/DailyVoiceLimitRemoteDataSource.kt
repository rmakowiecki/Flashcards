package com.rossomak.flashcards.core.data.source

import com.rossomak.flashcards.core.data.model.DailyVoiceLimitCounterDto

interface DailyVoiceLimitRemoteDataSource {

    /** Skips the cache. Null when the User has no counter, or one of another shape. Throws when the server is unreachable. */
    suspend fun getCounter(uid: String): DailyVoiceLimitCounterDto?
}
