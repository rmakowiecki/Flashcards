package com.rossomak.flashcards.core.data.source

import android.util.Base64
import com.google.firebase.functions.FirebaseFunctions
import com.google.firebase.functions.FirebaseFunctionsException
import com.google.firebase.functions.HttpsCallableReference
import com.google.firebase.functions.StreamResponse
import com.rossomak.flashcards.core.domain.model.DailyVoiceLimitReachedException
import com.rossomak.flashcards.core.domain.model.VoiceGradingEntitlementException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.reactive.asPublisher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test

class FirebaseVoiceGradingRemoteDataSourceTest {

    private val functions: FirebaseFunctions = mockk()
    private val callableReference: HttpsCallableReference = mockk()
    private val dataSource = FirebaseVoiceGradingRemoteDataSource(functions)

    @Before
    fun setUp() {
        mockkStatic(Base64::class)
        every { Base64.encodeToString(any(), any()) } returns ENCODED_AUDIO
        every { functions.getHttpsCallable(TRANSCRIBE_AND_GRADE_FUNCTION_NAME) } returns callableReference
    }

    @After
    fun tearDown() {
        unmockkStatic(Base64::class)
    }

    private fun stubStreamFailure(error: Throwable) {
        every { callableReference.stream(any()) } returns flow<StreamResponse> { throw error }.asPublisher()
    }

    /** How the SDK reports an error the server sent on a streamed call: INTERNAL, with the server's error as details. */
    private fun streamedServerError(status: String): FirebaseFunctionsException =
        functionsException(FirebaseFunctionsException.Code.INTERNAL, details = mapOf("message" to ERROR_MESSAGE, "status" to status))

    /** The SDK's constructor is Kotlin-internal; a real exception, not a mock, survives the publisher's thread. */
    private fun functionsException(code: FirebaseFunctionsException.Code, details: Any?): FirebaseFunctionsException =
        FirebaseFunctionsException::class.java
            .getConstructor(String::class.java, FirebaseFunctionsException.Code::class.java, Any::class.java)
            .newInstance(ERROR_MESSAGE, code, details)

    private suspend fun gradeAndCatch(): Throwable = shouldThrow<Throwable> {
        dataSource.transcribeAndGradeSpokenAnswer(CARD_ID, QUESTION, EXPECTED_ANSWER, spokenAnswer = null, wavBytes = WAV).collect()
    }

    @Test
    fun `a streamed resource-exhausted rejection surfaces as the Daily Voice Limit`() = runTest {
        val error = streamedServerError("RESOURCE_EXHAUSTED")
        stubStreamFailure(error)

        val thrown = gradeAndCatch()

        thrown.shouldBeInstanceOf<DailyVoiceLimitReachedException>()
        thrown.cause shouldBeSameInstanceAs error
    }

    @Test
    fun `a streamed permission-denied rejection surfaces as an entitlement rejection`() = runTest {
        stubStreamFailure(streamedServerError("PERMISSION_DENIED"))

        gradeAndCatch().shouldBeInstanceOf<VoiceGradingEntitlementException>()
    }

    @Test
    fun `a streamed internal error stays as it is`() = runTest {
        val error = streamedServerError("INTERNAL")
        stubStreamFailure(error)

        gradeAndCatch() shouldBeSameInstanceAs error
    }

    @Test
    fun `an error with no server status keeps the SDK code`() = runTest {
        stubStreamFailure(functionsException(FirebaseFunctionsException.Code.RESOURCE_EXHAUSTED, details = null))

        gradeAndCatch().shouldBeInstanceOf<DailyVoiceLimitReachedException>()
    }

    @Test
    fun `transcribe-only surfaces a streamed resource-exhausted rejection as the Daily Voice Limit`() = runTest {
        stubStreamFailure(streamedServerError("RESOURCE_EXHAUSTED"))

        val result = dataSource.transcribeAndSanitize(WAV)

        result.isFailure shouldBe true
        result.exceptionOrNull().shouldBeInstanceOf<DailyVoiceLimitReachedException>()
    }

    private companion object {
        const val TRANSCRIBE_AND_GRADE_FUNCTION_NAME = "transcribeAndGradeSpokenAnswer"
        const val ENCODED_AUDIO = "AAAA"
        const val ERROR_MESSAGE = "rejected"
        const val CARD_ID = "card-1"
        const val QUESTION = "What is a coroutine?"
        const val EXPECTED_ANSWER = "A suspendable computation."
        val WAV = byteArrayOf(1, 2, 3)
    }
}
