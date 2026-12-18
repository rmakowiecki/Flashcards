package com.rossomak.flashcards.core.domain.usecase

import com.rossomak.flashcards.core.domain.model.DailyVoiceLimitCounter
import com.rossomak.flashcards.core.domain.repository.DailyVoiceLimitRepository
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlinx.coroutines.test.runTest
import org.junit.Test

class IsDailyVoiceLimitReachedUseCaseTest {

    private val repository: DailyVoiceLimitRepository = mockk()

    // Shortly after midnight UTC it is still the evening before in New York; the server counts in UTC.
    private val clock = Clock.fixed(Instant.parse("2026-12-15T00:30:00Z"), ZoneId.of("America/New_York"))
    private val isDailyVoiceLimitReached = IsDailyVoiceLimitReachedUseCase(repository, clock)

    @Test
    fun `is true when today's UTC count has reached the limit`() = runTest {
        coEvery { repository.getDailyVoiceLimitCounter() } returns Result.success(DailyVoiceLimitCounter(day = TODAY_UTC, count = LIMIT, limit = LIMIT))

        isDailyVoiceLimitReached() shouldBe Result.success(true)
    }

    @Test
    fun `is false below the limit`() = runTest {
        coEvery { repository.getDailyVoiceLimitCounter() } returns Result.success(DailyVoiceLimitCounter(day = TODAY_UTC, count = LIMIT - 1, limit = LIMIT))

        isDailyVoiceLimitReached() shouldBe Result.success(false)
    }

    @Test
    fun `counts a counter from an earlier UTC day as nothing used`() = runTest {
        coEvery { repository.getDailyVoiceLimitCounter() } returns Result.success(DailyVoiceLimitCounter(day = TODAY_UTC.minusDays(1), count = LIMIT, limit = LIMIT))

        isDailyVoiceLimitReached() shouldBe Result.success(false)
    }

    @Test
    fun `judges the UTC day the read ends on`() = runTest {
        var now = Instant.parse("2026-12-14T23:59:59Z")
        val midnightClock: Clock = mockk { every { withZone(ZoneOffset.UTC) } answers { Clock.fixed(now, ZoneOffset.UTC) } }
        coEvery { repository.getDailyVoiceLimitCounter() } answers {
            now = Instant.parse("2026-12-15T00:00:01Z")
            Result.success(DailyVoiceLimitCounter(day = TODAY_UTC.minusDays(1), count = LIMIT, limit = LIMIT))
        }

        IsDailyVoiceLimitReachedUseCase(repository, midnightClock)() shouldBe Result.success(false)
    }

    @Test
    fun `is false with no counter`() = runTest {
        coEvery { repository.getDailyVoiceLimitCounter() } returns Result.success(null)

        isDailyVoiceLimitReached() shouldBe Result.success(false)
    }

    @Test
    fun `fails when the counter can't be read`() = runTest {
        val error = IOException("offline")
        coEvery { repository.getDailyVoiceLimitCounter() } returns Result.failure(error)

        isDailyVoiceLimitReached().exceptionOrNull() shouldBe error
    }

    private companion object {
        const val LIMIT = 100L
        val TODAY_UTC: LocalDate = LocalDate.parse("2026-12-15")
    }
}
