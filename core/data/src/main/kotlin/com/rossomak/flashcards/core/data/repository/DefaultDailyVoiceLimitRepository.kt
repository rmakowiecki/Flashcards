package com.rossomak.flashcards.core.data.repository

import com.rossomak.flashcards.core.common.logw
import com.rossomak.flashcards.core.data.mapper.toDomain
import com.rossomak.flashcards.core.data.source.DailyVoiceLimitRemoteDataSource
import com.rossomak.flashcards.core.domain.model.DailyVoiceLimitCounter
import com.rossomak.flashcards.core.domain.repository.AuthRepository
import com.rossomak.flashcards.core.domain.repository.DailyVoiceLimitRepository
import java.util.concurrent.TimeoutException
import javax.inject.Inject
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** The read gets [READ_TIMEOUT], so a slow network never holds Start for long. */
class DefaultDailyVoiceLimitRepository internal constructor(
    private val authRepository: AuthRepository,
    private val remoteDataSource: DailyVoiceLimitRemoteDataSource,
    private val ioDispatcher: CoroutineDispatcher,
) : DailyVoiceLimitRepository {

    @Inject
    constructor(authRepository: AuthRepository, remoteDataSource: DailyVoiceLimitRemoteDataSource) :
        this(authRepository, remoteDataSource, Dispatchers.IO)

    override suspend fun getDailyVoiceLimitCounter(): Result<DailyVoiceLimitCounter?> = withContext(ioDispatcher) {
        val uid = authRepository.getCurrentUser()?.uid ?: return@withContext Result.success(null)
        val counter = withTimeoutOrNull(READ_TIMEOUT) { readCounter(uid) }
            ?: Result.failure(TimeoutException("Daily Voice Limit read exceeded $READ_TIMEOUT"))
        counter.onFailure { exception -> logw(exception) { "Daily Voice Limit read failed" } }
    }

    // Generic catch is deliberate: this is the repository boundary converting any Firestore/task failure into Result.failure.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun readCounter(uid: String): Result<DailyVoiceLimitCounter?> = try {
        Result.success(remoteDataSource.getCounter(uid)?.toDomain())
    } catch (exception: CancellationException) {
        throw exception
    } catch (exception: Exception) {
        Result.failure(exception)
    }

    private companion object {
        val READ_TIMEOUT: Duration = 3.seconds
    }
}
