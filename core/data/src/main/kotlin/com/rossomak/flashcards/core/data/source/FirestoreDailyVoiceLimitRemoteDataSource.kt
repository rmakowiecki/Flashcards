package com.rossomak.flashcards.core.data.source

import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.Source
import com.rossomak.flashcards.core.data.model.DailyVoiceLimitCounterDto
import javax.inject.Inject
import kotlinx.coroutines.tasks.await

/** Reads the Daily Voice Limit counter the voice grading function writes before each paid answer. */
class FirestoreDailyVoiceLimitRemoteDataSource @Inject constructor(
    private val firestore: FirebaseFirestore,
) : DailyVoiceLimitRemoteDataSource {

    override suspend fun getCounter(uid: String): DailyVoiceLimitCounterDto? {
        val snapshot = firestore.collection(USERS_COLLECTION).document(uid)
            .collection(USAGE_COLLECTION).document(VOICE_GRADING_DOCUMENT)
            .get(Source.SERVER).await()
        val day = snapshot.getString(FIELD_DAY) ?: return null
        val count = snapshot.getLong(FIELD_COUNT) ?: return null
        val limit = snapshot.getLong(FIELD_LIMIT) ?: return null
        return DailyVoiceLimitCounterDto(day = day, count = count, limit = limit)
    }

    private companion object {
        const val USERS_COLLECTION = "users"
        const val USAGE_COLLECTION = "usage"
        const val VOICE_GRADING_DOCUMENT = "voiceGrading"
        const val FIELD_DAY = "day"
        const val FIELD_COUNT = "count"
        const val FIELD_LIMIT = "limit"
    }
}
