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

    // The day is read after the counter, so a read that ends past midnight UTC judges the new day.
    override suspend fun invoke(): Result<Boolean> = dailyVoiceLimitRepository.getDailyVoiceLimitCounter()
        .map { counter -> counter?.isLimitReachedOn(LocalDate.now(clock.withZone(ZoneOffset.UTC))) == true }
}
