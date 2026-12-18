package com.rossomak.flashcards.core.domain.repository

import com.rossomak.flashcards.core.domain.model.DailyVoiceLimitCounter

class FakeDailyVoiceLimitRepository : DailyVoiceLimitRepository {
    var counterResult: Result<DailyVoiceLimitCounter?> = Result.success(null)
    var getCounterCallCount: Int = 0

    override suspend fun getDailyVoiceLimitCounter(): Result<DailyVoiceLimitCounter?> {
        getCounterCallCount++
        return counterResult
    }
}
