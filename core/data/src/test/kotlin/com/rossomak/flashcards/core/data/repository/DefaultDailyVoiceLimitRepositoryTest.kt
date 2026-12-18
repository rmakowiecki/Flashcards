package com.rossomak.flashcards.core.data.repository

import com.rossomak.flashcards.core.data.model.DailyVoiceLimitCounterDto
import com.rossomak.flashcards.core.data.source.DailyVoiceLimitRemoteDataSource
import com.rossomak.flashcards.core.domain.model.AuthProvider
import com.rossomak.flashcards.core.domain.model.AuthUser
import com.rossomak.flashcards.core.domain.model.DailyVoiceLimitCounter
import com.rossomak.flashcards.core.domain.repository.FakeAuthRepository
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.io.IOException
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Test

class DefaultDailyVoiceLimitRepositoryTest {

    private val authRepository = FakeAuthRepository().apply { userToReturn = SIGNED_IN_USER }
    private val remoteDataSource: DailyVoiceLimitRemoteDataSource = mockk()

    private fun TestScope.createRepository() =
        DefaultDailyVoiceLimitRepository(authRepository, remoteDataSource, StandardTestDispatcher(testScheduler))

    @Test
    fun `getDailyVoiceLimitCounter maps the server's counter`() = runTest {
        coEvery { remoteDataSource.getCounter(USER_ID) } returns DailyVoiceLimitCounterDto(day = DAY, count = COUNT, limit = LIMIT)

        createRepository().getDailyVoiceLimitCounter() shouldBe
            Result.success(DailyVoiceLimitCounter(day = LocalDate.parse(DAY), count = COUNT, limit = LIMIT))
    }

    @Test
    fun `getDailyVoiceLimitCounter is null for a User with no counter`() = runTest {
        coEvery { remoteDataSource.getCounter(USER_ID) } returns null

        createRepository().getDailyVoiceLimitCounter() shouldBe Result.success(null)
    }

    @Test
    fun `getDailyVoiceLimitCounter is null with no User, without a server read`() = runTest {
        authRepository.userToReturn = null

        createRepository().getDailyVoiceLimitCounter() shouldBe Result.success(null)
        coVerify(exactly = 0) { remoteDataSource.getCounter(any()) }
    }

    @Test
    fun `getDailyVoiceLimitCounter fails when the server can't be reached`() = runTest {
        val error = IOException("offline")
        coEvery { remoteDataSource.getCounter(USER_ID) } throws error

        createRepository().getDailyVoiceLimitCounter().exceptionOrNull() shouldBe error
    }

    @Test
    fun `getDailyVoiceLimitCounter fails on a malformed day`() = runTest {
        coEvery { remoteDataSource.getCounter(USER_ID) } returns DailyVoiceLimitCounterDto(day = "not-a-day", count = COUNT, limit = LIMIT)

        createRepository().getDailyVoiceLimitCounter().exceptionOrNull().shouldBeInstanceOf<DateTimeParseException>()
    }

    @Test
    fun `getDailyVoiceLimitCounter fails when the read does not finish in time`() = runTest {
        coEvery { remoteDataSource.getCounter(USER_ID) } coAnswers { awaitCancellation() }

        createRepository().getDailyVoiceLimitCounter().exceptionOrNull().shouldBeInstanceOf<TimeoutException>()
    }

    private companion object {
        const val USER_ID = "user-1"
        const val DAY = "2026-12-15"
        const val COUNT = 42L
        const val LIMIT = 100L
        val SIGNED_IN_USER = AuthUser(uid = USER_ID, email = null, displayName = null, photoUrl = null, provider = AuthProvider.Google)
    }
}
