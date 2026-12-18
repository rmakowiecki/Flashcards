package com.rossomak.flashcards.core.domain.usecase

import com.rossomak.flashcards.core.domain.repository.DailyVoiceLimitRepository
import com.rossomak.flashcards.core.domain.usecase.base.NoParamUseCase
import java.time.Clock
import java.time.LocalDate
import java.time.ZoneOffset
import javax.inject.Inject

/** Whether the User reached today's Daily Voice Limit, judged on the UTC day the server counts in. */
class IsDailyVoiceLimitReachedUseCase @Inject constructor(
    private val dailyVoiceLimitRepository: DailyVoiceLimitRepository,
    private val clock: Clock,
) : NoParamUseCase<Result<Boolean>> {

    override suspend fun invoke(): Result<Boolean> {
        val todayUtc = LocalDate.now(clock.withZone(ZoneOffset.UTC))
        return dailyVoiceLimitRepository.getDailyVoiceLimitCounter()
            .map { counter -> counter?.isLimitReachedOn(todayUtc) == true }
    }
}
