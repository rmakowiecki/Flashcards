package com.rossomak.flashcards.core.data.mapper

import com.rossomak.flashcards.core.data.model.DailyVoiceLimitCounterDto
import com.rossomak.flashcards.core.domain.model.DailyVoiceLimitCounter
import java.time.LocalDate

fun DailyVoiceLimitCounterDto.toDomain(): DailyVoiceLimitCounter = DailyVoiceLimitCounter(day = LocalDate.parse(day), count = count, limit = limit)
