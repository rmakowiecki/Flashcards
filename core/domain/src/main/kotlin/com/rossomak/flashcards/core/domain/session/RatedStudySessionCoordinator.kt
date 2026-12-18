package com.rossomak.flashcards.core.domain.session

import com.rossomak.flashcards.core.domain.logging.DomainLogger
import com.rossomak.flashcards.core.domain.model.AppPermission
import com.rossomak.flashcards.core.domain.model.CaptureEvent
import com.rossomak.flashcards.core.domain.model.CardProgressEntry
import com.rossomak.flashcards.core.domain.model.FlashcardAttemptRating
import com.rossomak.flashcards.core.domain.model.FlashcardStudyProgressState
import com.rossomak.flashcards.core.domain.model.GradingFailureReason
import com.rossomak.flashcards.core.domain.model.PermissionStatus
import com.rossomak.flashcards.core.domain.model.PlaybackEvent
import com.rossomak.flashcards.core.domain.model.RatedSessionState
import com.rossomak.flashcards.core.domain.model.RatedSessionStateSnapshot
import com.rossomak.flashcards.core.domain.model.SessionPauseReason
import com.rossomak.flashcards.core.domain.model.SessionResult
import com.rossomak.flashcards.core.domain.model.TransportCommand
import com.rossomak.flashcards.core.domain.model.TransportCommandType
import com.rossomak.flashcards.core.domain.model.VoiceAnswerGradingEvent
import com.rossomak.flashcards.core.domain.model.VoiceCaptureFailureReason
import com.rossomak.flashcards.core.domain.model.VoicePlaybackState
import com.rossomak.flashcards.core.domain.model.VoiceSettings
import com.rossomak.flashcards.core.domain.model.sealRatedCardResults
import com.rossomak.flashcards.core.domain.model.type
import com.rossomak.flashcards.core.domain.repository.AudioInterruptionGateway
import com.rossomak.flashcards.core.domain.repository.PermissionGateway
import com.rossomak.flashcards.core.domain.repository.StudyVoicePlaybackGateway
import com.rossomak.flashcards.core.domain.repository.VoiceAnswerGradingRepository
import com.rossomak.flashcards.core.domain.repository.VoiceCaptureGateway
import com.rossomak.flashcards.core.domain.session.RatedSessionEffect.CancelBlipTimer
import com.rossomak.flashcards.core.domain.session.RatedSessionEffect.CancelGateTail
import com.rossomak.flashcards.core.domain.session.RatedSessionEffect.CancelGrading
import com.rossomak.flashcards.core.domain.session.RatedSessionEffect.CancelNoticeTail
import com.rossomak.flashcards.core.domain.session.RatedSessionEffect.CancelReleaseLinger
import com.rossomak.flashcards.core.domain.session.RatedSessionEffect.CancelSilenceTimer
import com.rossomak.flashcards.core.domain.session.RatedSessionEffect.Emit
import com.rossomak.flashcards.core.domain.session.RatedSessionEffect.EndForRevokedMicPermission
import com.rossomak.flashcards.core.domain.session.RatedSessionEffect.Grade
import com.rossomak.flashcards.core.domain.session.RatedSessionEffect.OpenListeningWindow
import com.rossomak.flashcards.core.domain.session.RatedSessionEffect.PausePlayback
import com.rossomak.flashcards.core.domain.session.RatedSessionEffect.Play
import com.rossomak.flashcards.core.domain.session.RatedSessionEffect.PlayListeningCue
import com.rossomak.flashcards.core.domain.session.RatedSessionEffect.PresentHeadQuestion
import com.rossomak.flashcards.core.domain.session.RatedSessionEffect.RestartVoiceStack
import com.rossomak.flashcards.core.domain.session.RatedSessionEffect.ResumeWithoutReading
import com.rossomak.flashcards.core.domain.session.RatedSessionEffect.SessionComplete
import com.rossomak.flashcards.core.domain.session.RatedSessionEffect.SetCaptureGate
import com.rossomak.flashcards.core.domain.session.RatedSessionEffect.SpeakNotice
import com.rossomak.flashcards.core.domain.session.RatedSessionEffect.StartBlipTimer
import com.rossomak.flashcards.core.domain.session.RatedSessionEffect.StartGateTail
import com.rossomak.flashcards.core.domain.session.RatedSessionEffect.StartManualRatingHold
import com.rossomak.flashcards.core.domain.session.RatedSessionEffect.StartNoticeTail
import com.rossomak.flashcards.core.domain.session.RatedSessionEffect.StartReleaseLinger
import com.rossomak.flashcards.core.domain.session.RatedSessionEffect.StartSilenceTimer
import com.rossomak.flashcards.core.domain.session.RatedSessionEffect.StartVoiceAnswering
import com.rossomak.flashcards.core.domain.session.RatedSessionEffect.StopFeedback
import com.rossomak.flashcards.core.domain.session.RatedSessionEffect.StopListening
import com.rossomak.flashcards.core.domain.session.RatedSessionEffect.StopVoiceAnswering
import com.rossomak.flashcards.core.domain.session.RatedSessionEffect.StopVoiceStack
import com.rossomak.flashcards.core.domain.session.RatedSessionEffect.SyncQueue
import com.rossomak.flashcards.core.domain.usecase.GetSessionStartDataUseCase
import java.time.Clock
import javax.inject.Inject
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Runs one Rated Study Session: loads its cards, holds the [RatedSessionReducer] state, runs every
 * effect and timer, and owns the queue, the advance, the Voice Answering round, every transport
 * command (in-app or from outside the app), the session clock and the result
 * ([ADR-0054](../../../../../../../docs/adr/0054-study-session-rules-in-domain-coordinators.md)).
 *
 * Its ViewModel calls [start] with `viewModelScope` and [stop] from `onCleared`. It never creates a
 * scope of its own. A voice-answering session keeps its delivery mode to the end: an unavailable
 * voice engine pauses it, and [play] restarts the voice stack.
 *
 * What other apps' audio does to the session ([AudioInterruptionGateway]) is decided by the reducer
 * from each signal and the time this coordinator stamps it with; this only runs the timers and the
 * capture gate that follow, and writes the log lines.
 */
@Suppress("LongParameterList", "TooManyFunctions") // one collaborator per seam, one command per session action.
class RatedStudySessionCoordinator @Inject constructor(
    private val getSessionStartData: GetSessionStartDataUseCase,
    private val playbackGateway: StudyVoicePlaybackGateway,
    private val captureGateway: VoiceCaptureGateway,
    private val interruptionGateway: AudioInterruptionGateway,
    private val gradingRepository: VoiceAnswerGradingRepository,
    private val permissionGateway: PermissionGateway,
    private val reducer: RatedSessionReducer,
    clock: Clock,
    private val timeSource: TimeSource.WithComparableMarks,
    private val logger: DomainLogger,
) {
    private val _sessionState = MutableStateFlow<RatedSessionStateSnapshot>(RatedSessionStateSnapshot.Loading)
    val sessionState: StateFlow<RatedSessionStateSnapshot> = _sessionState.asStateFlow()

    private val eventChannel = Channel<RatedSessionEvent>(Channel.UNLIMITED)
    val events: Flow<RatedSessionEvent> = eventChannel.receiveAsFlow()

    private val timekeeper = SessionTimekeeper(clock)

    private var scope: CoroutineScope? = null
    private lateinit var setup: RatedSessionSetup
    private lateinit var voiceSettings: VoiceSettings

    // null until the cards load; inputs arriving before then have nothing to act on.
    private var state: RatedSessionState? = null
    private var playback = VoicePlaybackState()

    private val pendingInputs = ArrayDeque<RatedSessionInput>()
    private var isDispatching = false

    private var isObservingVoiceStack = false
    private var isVoiceStackStarted = false
    private var listeningJob: Job? = null
    private var gradingJob: Job? = null
    private var noticeTailJob: Job? = null
    private var manualRatingHoldJob: Job? = null
    private var micRevokedEndJob: Job? = null
    private val releaseLingerTimer = ReleaseLingerTimer { dispatch(RatedSessionInput.ReleaseLingerElapsed) }
    private val interruptionTimers = InterruptionTimers(
        onBlipElapsed = { dispatch(RatedSessionInput.BlipElapsed) },
        onGateTailElapsed = { dispatch(RatedSessionInput.GateTailElapsed) },
    )
    private var isMicPermissionRevoked = false
    private var hasEnded = false
    private var pushedTransportCommands: Set<TransportCommandType>? = null
    private var pushedSessionProgress: Pair<Int, Int>? = null

    /**
     * The session-start progress read, merged across the routed Subcategories. A failed read leaves
     * it empty rather than blocking the session: every card then simply counts as not previously
     * mastered. The server re-reads prior progress itself and never trusts this.
     */
    internal var priorProgressByCardId: Map<String, CardProgressEntry> = emptyMap()
        private set

    fun start(scope: CoroutineScope, setup: RatedSessionSetup) {
        check(this.scope == null) { "A coordinator runs one session" }
        this.scope = scope
        this.setup = setup
        voiceSettings = setup.voiceSettings
        scope.launch { load() }
    }

    /** Synchronous: `viewModelScope` is already cancelled when `onCleared` runs. */
    fun stop() {
        stopVoiceStack()
        noticeTailJob?.cancel()
        manualRatingHoldJob?.cancel()
        releaseLingerTimer.cancel()
        interruptionTimers.cancelAll()
        micRevokedEndJob?.cancel()
    }

    fun submitManualRating(rating: FlashcardAttemptRating) {
        dispatch(RatedSessionInput.ManualRatingSubmitted(rating))
    }

    /** The manual reveal: only a session without voice answering offers it. */
    fun revealAnswer() {
        dispatch(RatedSessionInput.AnswerRevealed)
    }

    fun play() {
        applyPlay()
    }

    fun pause() {
        dispatch(RatedSessionInput.PauseRequested)
    }

    fun next() {
        dispatch(RatedSessionInput.CardSkipped)
    }

    fun previous() {
        dispatch(RatedSessionInput.PreviousRequested)
    }

    /** Skips the grading feedback being read and moves on; does nothing once it has ended or paused. */
    fun skipFeedback() {
        dispatch(RatedSessionInput.FeedbackSkipRequested)
    }

    /**
     * Keeps the session going, but stops it on the answered card at the auto-advance point until
     * [releaseAdvance]. A hold is not a pause: a pause, play or skip resolves it.
     */
    fun holdAdvance() {
        dispatch(RatedSessionInput.AdvanceHoldRequested)
    }

    /**
     * Moves on and plays only when still held at the auto-advance point, after the release linger
     * keeps the held card on screen a moment longer; otherwise it only drops the request.
     */
    fun releaseAdvance() {
        dispatch(RatedSessionInput.AdvanceHoldReleased)
    }

    /** Pauses a playing session until [endTemporaryPause]; a user pause or play in between replaces it. */
    fun pauseTemporarily() {
        dispatch(RatedSessionInput.TemporaryPauseRequested)
    }

    /** Plays again only when the session is still paused by [pauseTemporarily]. */
    fun endTemporaryPause() {
        dispatch(RatedSessionInput.TemporaryPauseEnded)
    }

    /** Applies to the rest of this session, including a voice stack restarted later. */
    fun applyVoiceSettings(settings: VoiceSettings) {
        voiceSettings = settings
        if (playback.isActive) {
            playbackGateway.setSpeechRate(settings.speechRate)
            playbackGateway.setVoice(settings.voiceId)
        }
    }

    /**
     * Ends the session exactly once, whether the last card finished or the user left. With at least one
     * Studied card, seals the result and reports it as [RatedSessionEvent.SessionEnded]. With none,
     * such as leaving before the cards load or before any rating, reports
     * [RatedSessionEvent.SessionDiscarded] and seals nothing. The voice stack stops here, not at
     * `onCleared`, so nothing is read or heard while the screen navigates away.
     */
    fun end(abandoned: Boolean) {
        if (hasEnded) return
        hasEnded = true
        stop()
        // A failed load already sent the screen back to Preview.
        if (_sessionState.value == RatedSessionStateSnapshot.LoadFailed) return
        val cardResults = state?.let { sealRatedCardResults(it, abandoned) } ?: emptyList()
        if (cardResults.isEmpty()) {
            eventChannel.trySend(RatedSessionEvent.SessionDiscarded)
            return
        }
        val result = timekeeper.seal { at ->
            SessionResult.Rated(
                id = timekeeper.sessionId,
                startedAt = timekeeper.startedAt ?: at,
                durationSeconds = 0, // overwritten by the seal
                abandoned = abandoned,
                categoryId = setup.categoryId,
                categoryName = setup.categoryName,
                subcategoryIds = setup.subcategoryIds,
                subcategoryNames = setup.subcategoryNames,
                sourceType = setup.sourceType,
                cardResults = cardResults,
                // studyDate and dailyGoalMinutes are never read from here: the Summary screen
                // computes the real values when it rebuilds the result. The UTC offset is the real
                // value captured at session start.
                studyDate = "",
                studyDateUtcOffsetMinutes = timekeeper.utcOffsetMinutes,
                dailyGoalMinutes = 0,
                voiceAnsweringEnabled = setup.voiceAnsweringEnabled,
            )
        }
        eventChannel.trySend(RatedSessionEvent.SessionEnded(result))
    }

    // Card selection happens on the Preview screen (ADR-0004); the session only resolves the routed
    // ids, in routed order.
    private suspend fun load() {
        val sessionStartData = getSessionStartData(setup.subcategoryIds)
        // Left before the cards arrived: the session was already discarded.
        if (hasEnded) return
        val flashcards = sessionStartData.flashcardsResult.getOrElse {
            _sessionState.value = RatedSessionStateSnapshot.LoadFailed
            return
        }
        priorProgressByCardId = sessionStartData.priorProgressByCardId
        val cardsById = flashcards.associateBy { it.id }
        val sessionCards = setup.cardIds.mapNotNull(cardsById::get)
        // Preview drew these ids from the same cards moments ago, so none matching is a load failure too.
        if (sessionCards.isEmpty()) {
            _sessionState.value = RatedSessionStateSnapshot.LoadFailed
            return
        }
        val previouslyMasteredCardIds = priorProgressByCardId
            .filterValues { it.state == FlashcardStudyProgressState.Mastered }
            .keys
        state = reducer.seed(
            cards = sessionCards,
            attemptsLimit = setup.attemptsLimit,
            partialRatingCardRequeueingEnabled = setup.partialRatingCardRequeueingEnabled,
            previouslyMasteredCardIds = previouslyMasteredCardIds,
            isVoiceAnsweringSession = setup.voiceAnsweringEnabled,
        )
        publish()
        timekeeper.start()
        if (state?.isVoiceAnsweringSession != true) return
        // Preview only starts a voice-answering session with the microphone granted; a session
        // restored after it was revoked in system Settings ends instead.
        if (isMicrophoneGranted()) startVoiceStack(startVoiceAnswering = true) else onMicPermissionRevoked()
    }

    /**
     * The player never reads on by itself: a play while voice answering is paused reads the
     * question and stops, and never falls back to reading answers.
     */
    private fun startVoiceStack(startVoiceAnswering: Boolean) {
        val current = state ?: return
        observeVoiceStack()
        isVoiceStackStarted = true
        playbackGateway.start(
            cards = current.remainingCards,
            startIndex = 0,
            sessionTitle = setup.sessionTitle,
            isVoiceAnsweringSession = true,
        )
        playbackGateway.setSpeechRate(voiceSettings.speechRate)
        playbackGateway.setVoice(voiceSettings.voiceId)
        if (startVoiceAnswering) captureGateway.startVoiceAnswering()
    }

    private fun observeVoiceStack() {
        if (isObservingVoiceStack) return
        isObservingVoiceStack = true
        val scope = requireNotNull(scope)
        // First, so a call that was already ringing when the stack started is known before the player's first report.
        scope.launch {
            interruptionGateway.signals.collect { signal ->
                dispatch(RatedSessionInput.AudioEnvironmentChanged(signal, timeSource.markNow()))
            }
        }
        scope.launch {
            playbackGateway.state.collect { playbackState ->
                playback = playbackState
                dispatch(RatedSessionInput.PlaybackChanged(playbackState))
            }
        }
        scope.launch { playbackGateway.playbackEvents.collect(::onPlaybackEvent) }
        scope.launch { captureGateway.captureEvents.collect(::onCaptureEvent) }
    }

    private fun onPlaybackEvent(event: PlaybackEvent) {
        when (event) {
            is PlaybackEvent.ExternalCommand -> onExternalCommand(event.command)
            is PlaybackEvent.QuestionFinished -> dispatch(RatedSessionInput.QuestionFinished(event.cardId))
            is PlaybackEvent.NoticeFinished -> dispatch(RatedSessionInput.NoticeFinished(event.notice))
            PlaybackEvent.EngineUnavailable -> dispatch(RatedSessionInput.PlaybackEngineUnavailable)
            // A Rated session never asks the player to present an answer.
            is PlaybackEvent.AnswerRevealed, is PlaybackEvent.AnswerFinished -> Unit
        }
    }

    /**
     * Applied exactly like the matching in-app command. A controller's stop only pauses. A command
     * the session does not offer right now is ignored: a controller can race the update of the
     * offered set. A command that changed the session is then reported, so the screen can react to it.
     * An ended session ignores them.
     */
    private fun onExternalCommand(command: TransportCommand) {
        if (hasEnded) return
        val current = state ?: return
        if (command.type !in current.availableTransportCommands) return
        val isChanged = when (command) {
            TransportCommand.Play -> applyPlay()
            TransportCommand.Pause, TransportCommand.Stop -> dispatch(RatedSessionInput.PauseRequested)
            TransportCommand.Next -> dispatch(RatedSessionInput.CardSkipped)
            TransportCommand.Previous -> dispatch(RatedSessionInput.PreviousRequested)
            TransportCommand.PreviousCard, is TransportCommand.JumpTo -> false
        }
        if (isChanged) eventChannel.trySend(RatedSessionEvent.ExternalTransportCommand(command))
    }

    /**
     * One play for every source (the app, a headset, the notification): after an engine failure or
     * a voice-answer pause it resumes, otherwise the voice round plays by its phase. A Rated
     * voice-answering session never plays with Voice Answering off.
     *
     * Returns whether it changed the session; a resume always does.
     */
    private fun applyPlay(): Boolean {
        val current = state ?: return false
        val isResume = current.pauseReason == SessionPauseReason.VoiceEngineUnavailable || current.voiceAnswerPauseReason != null
        if (!isResume) return dispatch(RatedSessionInput.PlayRequested)
        requestResume()
        return true
    }

    /**
     * Reads the microphone permission first (ADR-0052), then lets the reducer decide what the resume
     * does. The pause is read after the check, so a second resume that waited behind the first finds
     * nothing left to resume.
     */
    private fun requestResume() {
        requireNotNull(scope).launch {
            val isMicrophonePermitted = state?.isVoiceAnsweringSession != true || isMicrophoneGranted()
            dispatch(RatedSessionInput.ResumeRequested(isMicrophonePermitted))
        }
    }

    private fun onCaptureEvent(event: CaptureEvent) {
        val input = when (event) {
            CaptureEvent.MicrophoneOpened -> RatedSessionInput.MicrophoneOpened
            CaptureEvent.SpeechStarted -> RatedSessionInput.SpeechStarted
            CaptureEvent.SpeechEnded -> RatedSessionInput.SpeechEnded
            is CaptureEvent.UtteranceCaptured -> RatedSessionInput.UtteranceCaptured(event.obfuscatedWav)
            is CaptureEvent.CaptureFailed -> RatedSessionInput.CaptureFailed(event.reason)
        }
        dispatch(input)
    }

    /**
     * Runs one input at a time, in arrival order, even when an effect feeds another input back.
     * Returns whether the inputs run changed the session: its state, or anything the coordinator had
     * to do. An input queued behind one already running reports `false`.
     */
    private fun dispatch(input: RatedSessionInput): Boolean {
        pendingInputs.addLast(input)
        if (isDispatching) return false
        isDispatching = true
        val stateBefore = state
        var hasEffects = false
        try {
            while (pendingInputs.isNotEmpty()) {
                val next = pendingInputs.removeFirst()
                val current = state ?: continue
                val transition = reducer.reduce(current, next)
                state = transition.state
                hasEffects = hasEffects || transition.effects.isNotEmpty()
                transition.effects.forEach(::run)
            }
        } finally {
            isDispatching = false
        }
        publish()
        return hasEffects || state != stateBefore
    }

    @Suppress("CyclomaticComplexMethod") // one branch per effect, exhaustive over the sealed type.
    private fun run(effect: RatedSessionEffect) {
        val scope = requireNotNull(scope)
        when (effect) {
            is SyncQueue -> if (isVoiceStackStarted) playbackGateway.updateQueue(effect.cards)
            PresentHeadQuestion -> playbackGateway.presentQuestion(0)
            // A microphone that cannot be prepared, or never reports it records, fails the round
            // like a microphone that dropped out. The silence timer waits for the microphone to open.
            is OpenListeningWindow -> {
                listeningJob?.cancel()
                listeningJob = scope.launch {
                    val prepared = withTimeoutOrNull(ROUTE_READY_TIMEOUT) { captureGateway.prepareListening() }
                    if (prepared == null) {
                        logger.warn { "Microphone not prepared after $ROUTE_READY_TIMEOUT, voice answering paused" }
                        dispatch(RatedSessionInput.CaptureFailed(VoiceCaptureFailureReason.BluetoothMicUnavailable))
                        return@launch
                    }
                    captureGateway.startListening()
                    delay(MICROPHONE_OPEN_TIMEOUT)
                    logger.warn { "Microphone did not open after $MICROPHONE_OPEN_TIMEOUT, voice answering paused" }
                    dispatch(RatedSessionInput.CaptureFailed(VoiceCaptureFailureReason.CaptureLoopError("Microphone did not open")))
                }
            }
            StartSilenceTimer -> {
                listeningJob?.cancel()
                listeningJob = scope.launch {
                    delay(SILENCE_TIMEOUT)
                    dispatch(RatedSessionInput.SilenceTimedOut)
                }
            }
            PlayListeningCue -> captureGateway.playListeningCue()
            StopListening -> {
                listeningJob?.cancel()
                captureGateway.stopListening()
            }
            CancelSilenceTimer -> listeningJob?.cancel()
            is Grade -> grade(effect)
            CancelGrading -> gradingJob?.cancel()
            is SpeakNotice -> playbackGateway.speakNotice(effect.notice)
            StartNoticeTail -> {
                noticeTailJob?.cancel()
                noticeTailJob = scope.launch {
                    delay(NOTICE_TAIL)
                    dispatch(RatedSessionInput.NoticeTailElapsed)
                }
            }
            CancelNoticeTail -> noticeTailJob?.cancel()
            StartReleaseLinger -> releaseLingerTimer.start(scope)
            CancelReleaseLinger -> releaseLingerTimer.cancel()
            StopFeedback -> playbackGateway.stopFeedback()
            PausePlayback -> playbackGateway.pause()
            Play -> playbackGateway.play()
            ResumeWithoutReading -> playbackGateway.resumeWithoutReading()
            StopVoiceAnswering -> {
                listeningJob?.cancel()
                captureGateway.stopVoiceAnswering()
            }
            StartVoiceAnswering -> captureGateway.startVoiceAnswering()
            StopVoiceStack -> {
                logger.warn { "Voice engine unavailable, Rated session paused" }
                stopVoiceStack()
            }
            RestartVoiceStack -> {
                playbackGateway.stop()
                startVoiceStack(startVoiceAnswering = false)
            }
            EndForRevokedMicPermission -> onMicPermissionRevoked()
            is Emit -> eventChannel.trySend(effect.event)
            SessionComplete -> end(abandoned = false)
            is SetCaptureGate -> captureGateway.setCaptureGate(effect.closed)
            is StartBlipTimer -> interruptionTimers.startBlip(scope, effect.duration)
            CancelBlipTimer -> interruptionTimers.cancelBlip()
            StartGateTail -> interruptionTimers.startGateTail(scope)
            CancelGateTail -> interruptionTimers.cancelGateTail()
            StartManualRatingHold -> startManualRatingHold(scope)
        }
    }

    private fun startManualRatingHold(scope: CoroutineScope) {
        manualRatingHoldJob?.cancel()
        manualRatingHoldJob = scope.launch {
            delay(MANUAL_RATING_HOLD)
            dispatch(RatedSessionInput.ManualRatingHoldElapsed)
        }
    }

    /**
     * The grade and a failure are both held until the transcript has been on screen for its minimum
     * time. The recorded answer is only ever handed to this call.
     */
    private fun grade(effect: Grade) {
        gradingJob?.cancel()
        gradingJob = requireNotNull(scope).launch {
            gradingRepository
                .transcribeAndGradeSpokenAnswer(
                    cardId = effect.card.id,
                    question = effect.card.question,
                    expectedAnswer = effect.card.answer,
                    spokenAnswer = effect.card.answerSpoken?.takeIf { it.isNotBlank() },
                    obfuscatedAnswerWav = effect.obfuscatedWav,
                )
                .holdGradedUntilTranscriptShown(timeSource = timeSource)
                .catch { exception ->
                    logger.error(exception) { "Voice answer grading threw instead of failing" }
                    emit(VoiceAnswerGradingEvent.Failed(GradingFailureReason.ServiceError))
                }
                .collect { event ->
                    when (event) {
                        is VoiceAnswerGradingEvent.TranscriptReady -> dispatch(RatedSessionInput.TranscriptReady(event.sanitizedTranscript))
                        is VoiceAnswerGradingEvent.Graded -> dispatch(RatedSessionInput.VoiceAnswerGraded(event.grade))
                        is VoiceAnswerGradingEvent.Failed -> {
                            logger.error { "Voice answer grading failed: ${event.reason}" }
                            dispatch(RatedSessionInput.GradingFailed(event.reason))
                        }
                        VoiceAnswerGradingEvent.DailyLimitReached -> dispatch(RatedSessionInput.DailyVoiceLimitReached)
                    }
                }
        }
    }

    /** The stopped player's last state is dropped too, so nothing acts on a player that no longer plays. */
    private fun stopVoiceStack() {
        listeningJob?.cancel()
        gradingJob?.cancel()
        captureGateway.stopVoiceAnswering()
        playbackGateway.stop()
        isVoiceStackStarted = false
        playback = VoicePlaybackState()
    }

    private suspend fun isMicrophoneGranted(): Boolean =
        permissionGateway.observeStatus(AppPermission.RecordAudio).first() == PermissionStatus.Granted

    /**
     * The coordinator never prompts: the Preview screen does. It stops voice, reports the revoked
     * permission so the screen can explain it, and ends the session as abandoned once the user had
     * [MIC_REVOKED_END_DELAY] to read that.
     */
    private fun onMicPermissionRevoked() {
        if (isMicPermissionRevoked) return
        isMicPermissionRevoked = true
        stopVoiceStack()
        eventChannel.trySend(RatedSessionEvent.MicPermissionRevoked)
        micRevokedEndJob = requireNotNull(scope).launch {
            delay(MIC_REVOKED_END_DELAY)
            end(abandoned = true)
        }
    }

    /**
     * Publishes the snapshot, and hands the system transport controls the same commands and counter
     * the screen shows, so the two never drift apart. Unchanged values are not sent again.
     */
    private fun publish() {
        val current = state ?: return
        val availableCommands = current.availableTransportCommands
        if (current.isVoiceAnsweringSession) {
            if (availableCommands != pushedTransportCommands) {
                pushedTransportCommands = availableCommands
                playbackGateway.setAvailableCommands(availableCommands)
            }
            val progress = current.completedCount to current.distinctCardCount
            if (progress != pushedSessionProgress) {
                pushedSessionProgress = progress
                playbackGateway.setSessionProgress(completedCount = progress.first, totalCount = progress.second)
            }
        }
        _sessionState.value = with(current) {
            RatedSessionStateSnapshot.Running(
                cards = remainingCards,
                completedCount = completedCount,
                distinctCardCount = distinctCardCount,
                currentCardRatings = currentCardRatings,
                isAnswerRevealed = isAnswerRevealed,
                playback = playback,
                round = round,
                isShortNoticeSpeaking = isShortNoticeSpeaking,
                voiceAnswerPauseReason = voiceAnswerPauseReason,
                isHeldAtAdvancePoint = isHeldAtAdvancePoint,
                pauseReason = pauseReason,
                isPausedWhileGrading = isPausedWhileGrading,
                isPausedAfterFeedback = isPausedAfterFeedback,
                availableTransportCommands = availableCommands,
            )
        }
    }
}
