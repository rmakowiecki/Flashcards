# Voice Answering

Voice Answering is the hands-free delivery of a Rated Study Session. The app reads each question aloud and listens for the User's spoken answer. It obfuscates the voice on the device, then has the answer transcribed and graded on the server, and the grade becomes the Flashcard's **Rating**. It works with the screen on, where the User sees the recognized answer and the grade, and with the screen off, where everything is heard ([ADR-0028](../adr/0028-voice-answering-not-background-only-streamed-transcript-then-grade.md)).

Voice Answering exists only in Rated sessions ([ADR-0025](../adr/0025-voice-answering-rated-mode-only.md)). It is chosen on the Preview Study Session Screen, which also asks for the microphone, and it is fixed for the session ([preview-study-session.md](preview-study-session.md)). What a Rating does to the queue, including the re-insertion after a silence or a grading failure, is in [rated-mode.md](rated-mode.md). The playback service, the system controls, audio interruptions and voice engine failure, shared with Fast read-aloud, are in [study-session.md](study-session.md#spoken-sessions).

## The round

Each card on screen goes through one round:

1. **Question.** The question is read aloud through the same speech engine Fast mode uses, with the card's spoken version when it has one. The reading stops after the question, and the answer is never read ([ADR-0031](../adr/0031-voice-answering-shared-tts-engine-silence-timeout-grade-bands.md)).
2. **Listening.** Only once the question has finished does the app open the microphone, so it never hears its own voice. A short cue plays when the microphone really records. If no speech starts within the silence timeout, the round counts as a silence. Once speech starts, the app listens until the User stops speaking.
3. **Grading.** When the User stops speaking, the card's answer is revealed, so the User can check what they missed while grading runs ([ADR-0026](../adr/0026-voice-grade-unifies-with-rating-reveal-tied-to-speech-end.md)). The answer, once obfuscated, is sent to the server. The recognized answer arrives first, and shows until the grade does, for at least a moment so it can be read ([ADR-0053](../adr/0053-voice-answer-sheet-states-and-live-input-level.md)).
4. **Feedback.** The grade is applied as the card's Rating at once, exactly as a manual tap would. The card stays on screen while its feedback is spoken: the Rating's spoken name, then the grader's rationale. The rationale is as short as it can be and, except for a non-answer, never repeats the whole expected answer, which is already revealed on the card. A Correct grade needs every core idea the question asks for; missing supporting detail, such as an example or an exception, never lowers it. A Correct one is empty, or names the one supporting point missed. A Partial one names only what was missing or wrong. A Failed one says what was wrong and gives the key correct idea in a clause. A non-answer, such as "I don't know", gets a condensed version of the expected answer instead, or the whole of it when it is already short, so this is where the User hears it. The grade's percentage is never shown or spoken.
5. **Next card.** After the feedback and a short pause, the session reaches its auto-advance point and reads the next question. An open dialog holds the session there ([study-session.md](study-session.md#dialogs)).

A grade that arrives for a card that is no longer on screen keeps no Rating, but its feedback is still spoken.

## On screen

The bottom panel shows one thing at a time:

- the transport row and the voice settings button, while a question is read or the round is paused;
- a live microphone indicator while listening;
- a progress disc while the microphone is being prepared, while grading runs without a transcript, and during any short notice;
- the progress disc beside the recognized answer once it arrives;
- the Rating ("Correct", "Partial" or "Failed") and the grader's rationale while the feedback is spoken. The rationale on screen may show short code as inline code. The spoken one says the code in words instead. An empty rationale shows the Rating alone.

Voice settings can be changed only from the transport row, never mid-round. The indicator follows the real microphone level, of any sound and not only speech, to show that the microphone hears the User. The level is computed on the device and is never logged, stored or uploaded. How the level is measured, shaped and drawn is in [voice-capture-indicator.md](voice-capture-indicator.md).

The recognized answer is the User's, not the Flashcard's. It shows only in the panel, only until the grade, and it is never read aloud or exposed to TalkBack. TalkBack hears one announcement per step: listening, grading, then the Rating's name.

## Notices and pauses

Short notices are spoken by a second, separate voice and, for a User watching, also shown as a snackbar. Each one finishes even if the User pauses.

- **Silence.** Nothing was heard in time. A notice says so, and the card is re-inserted unanswered, using no Attempt.
- **Grading failure.** The answer could not be graded, either because there was no connection or because the service had a problem, and the notice names which. The card is re-inserted the same way. Its answer stays revealed through the notice, because the round reached grading.
- **Three in a row.** The third silence in a row, or the third grading failure in a row, pauses voice answering with a notice instead. The two counts are separate, and a graded answer or a resume resets them.
- **Microphone failure.** The microphone could not be prepared or did not start recording, or it stopped working. Voice answering pauses on the current card without re-inserting it. Its answer is hidden again, even when grading had revealed it.
- **Daily Voice Limit.** The server refused the answer because the User has used today's [Daily Voice Limit](#daily-voice-limit). Voice answering pauses at once on the current card, with its own notice: voice answering is back tomorrow, and manual rating is available in a new session. The card is not re-inserted, its answer is hidden again, no Attempt is used, and the two in-a-row counts stay as they were. This is the only grading failure the User is told the cause of; every other one is a connection or service problem.

A paused voice round offers only play. Play resumes voice answering from the current card's question. After the Daily Voice Limit, the next answer asks the server again, which refuses it cheaply until the limit resets. The User can leave the session as usual; the delivery never switches to manual rating. If the microphone permission is gone by then, the session ends instead ([study-session.md](study-session.md#session-termination)).

## Transport by phase

The session decides which commands are offered at each moment, for the in-app row and the system controls alike ([study-session.md](study-session.md#spoken-sessions)). A Rated session never offers going back one card or jumping to one.

- **At the question**, playing or paused: next, previous, and play or pause. Next re-inserts the card unanswered, as after a silence. Previous reads the question again in place.
- **While listening, grading or a short notice plays**: pause only.
- **While the feedback plays**: pause and next. Next skips the rest of the feedback and moves on.
- **Paused after the feedback, or at the auto-advance point**: play and next. Play after a paused feedback reads it again from the start, and play at the auto-advance point moves on. Next moves on.

A pause while listening closes the microphone, and play reads the question again with nothing counted. A pause while grading lets grading finish: the grade is applied, and its feedback waits for play.

## Capture

Capture runs only inside the session's foreground playback service, never outside a session.

**Detecting the answer.** The microphone records small frames, and an on-device neural voice activity detector marks where speech starts and ends. One answer is the audio from speech start until the speaker has been silent for a moment. The app listens by voice activity alone, with no button, because the phone may be in a pocket.

**Routing.** When a Bluetooth headset with a microphone is connected, capture must use that microphone, preferring LE Audio and falling back to classic Bluetooth. A headset without a microphone leaves the phone's microphone in use. The headset's microphone link is opened only for the listening window and closed right after. The rest of the time the headset stays on its media link, so its buttons work and playback keeps full quality. A capture that expects the headset's microphone never falls back to the phone's microphone, which would be muffled in a pocket. If the headset's microphone is not ready in time, that is a microphone failure. A headset that connects or drops mid-session takes effect at the next answer, never mid-recording. Routing goes by device type, so no Bluetooth permission is needed ([ADR-0027](../adr/0027-bluetooth-mic-capture-le-audio-first-sco-fallback-bt-strict-screen-off.md)).

## Privacy

- **Obfuscated on the device.** Before an answer leaves the phone, its pitch and formants are shifted together by a random factor, redrawn each time the microphone opens for listening. Its timing is then restored, so the speech stays intelligible to transcription. The raw recording is wiped as soon as the obfuscated copy exists. This deters casual re-identification and voice cloning. It is not strong anonymization. The transform and its math are in [voice-obfuscation.md](voice-obfuscation.md).
- **Never stored by us.** The obfuscated audio is sent once per answer and kept nowhere, on the device or our server. ElevenLabs keeps the audio and the transcript by default and may use them to improve its services, its AI models included; turning retention off needs its zero retention mode, which is for enterprise customers only. So the Play Data safety form declares voice recordings as collected, shared and not ephemeral, and the in-app notice and the privacy policy both name this use. The request attaches no User identifier, but the audio carries anything the User says, personal details included, so the in-app notice and the privacy policy ask Users to avoid saying them. In the app, the transcript and the grade exist only during the round. A session records only the resulting Ratings ([session-submission.md](session-submission.md)).
- **No keys in the app.** The transcription and model keys stay on the server, which is why grading needs a backend at all ([ADR-0024](../adr/0024-voice-grading-cloud-function-proxy.md)).

## Backend

Each answer is one call to a streaming Firebase callable function, which carries the signed-in User's identity ([ADR-0029](../adr/0029-voice-grading-two-callables-payload-inferred-debug-mode.md)). The function:

1. rejects a call without a valid App Check token ([ADR-0076](../adr/0076-app-check-on-the-callables.md)), a caller who is not **Premium**, or is a Guest ([Entitlement](#entitlement)), and an empty or oversized recording;
2. counts the answer against the User's [Daily Voice Limit](#daily-voice-limit), or rejects it when the limit is used up;
3. transcribes the audio with ElevenLabs Scribe;
4. has a language model clean the transcript: filler words and repetitions are normalized, and personal details the User happened to say are removed;
5. streams that cleaned transcript back at once, so the app can show it before grading ends;
6. has a language model grade the cleaned answer against the question and the expected answer, as a percentage and a rationale in two forms, one to show and one to speak, and returns them. The app also sends the card's spoken answer when it has one, so the spoken rationale reuses its wording. The server strips any markdown the model wrote, except short inline code in the shown form.

Both model steps use Gemini on Vertex AI. The app maps the percentage to a Rating: below 30 is Failed, 30 to 74 is Partial, 75 and above is Correct ([ADR-0031](../adr/0031-voice-answering-shared-tts-engine-silence-timeout-grade-bands.md)).

The whole call runs within one time budget, with no retry, because a retry would upload the answer again inside the same budget. A call that runs out of time, or fails for lack of a connection, is a no-connection failure. The server gives up just before the app does, with its own error, so a slow service reads as a service problem. A Daily Voice Limit rejection is its own failure. Every other failure, including a missing entitlement, is a service problem.

Called without a question and an expected answer, the same function only transcribes and cleans. The debug build's voice tab uses this mode; its calls count against the Daily Voice Limit too, and the tab shows a rejection as its own result. That tab tests each stage separately: voice activity detection, raw capture, obfuscation, transcription and grading.

## Daily Voice Limit

Every graded answer costs money, and every User is Premium for now, so each User may have only so many answers graded per day: the **Daily Voice Limit** ([ADR-0080](../adr/0080-daily-voice-limit-counted-server-side-per-utc-day.md)).

- **What counts.** Every call that passes App Check, the Premium check and the payload checks counts, in one transaction before the first paid call. An answer whose grading later fails still counts, and so does a debug-mode call. A caller who is not Premium is never counted. Concurrent answers from one User cannot both take the last one.
- **The limit.** One default for every User, a parameter of the function changed by redeploying, with no code change. An admin can give one User their own limit on their Premium record ([firestore-schema.md](firestore-schema.md#entitlement)).
- **The day.** Midnight UTC, known only to the server; the app sends nothing it would have to trust. The notice says "tomorrow" and names no time.
- **The counter.** The server records the day, the count and the limit in a document the User may read, so the Preview Study Session Screen can switch a User at the limit to manual rating before the session starts ([preview-study-session.md](preview-study-session.md#premium-and-connection)).
- **Reaching it mid-session.** The server rejects the answer with its own error before any paid call, and voice answering pauses ([Notices and pauses](#notices-and-pauses)).

## Entitlement

Voice Answering is a **Premium** feature. The server checks Premium on every call and never trusts the app's view of it. It refuses a Guest first, whatever the Guest's record says, then reads the User's Premium record ([firestore-schema.md](firestore-schema.md#entitlement)). The User may read that record too; nothing reports Premium to the app through a function.

For now every new account gets Premium as soon as it is created, Guests included, so a Guest keeps it after linking Google or GitHub ([ADR-0071](../adr/0071-premium-auto-granted-on-auth-user-creation.md)). Admins revoke or grant it by hand. Syncing it from purchases is planned ([planned/voice-answering.md](planned/voice-answering.md)).

The app checks Premium too, but only to decide what to offer: the Preview Study Session Screen asks the server on Start and switches a User who is not Premium to manual rating with a coming-soon message, or a no-connection dialog when it can't ask ([preview-study-session.md](preview-study-session.md#premium-and-connection)). A User who loses Premium mid-session is not told so: every answer then fails as a service problem, each failure re-inserts the card, and the third in a row pauses voice answering.

## Related

- [rated-mode.md](rated-mode.md): Ratings, Attempts, the queue and re-insertion.
- [study-session.md](study-session.md): the shared screen, spoken sessions, interruptions and termination.
- [preview-study-session.md](preview-study-session.md): choosing Voice Answering and the microphone handshake.
- [planned/voice-answering.md](planned/voice-answering.md): entitlement sync from purchases.
- [firestore-schema.md](firestore-schema.md): the entitlement record.
- [voice-obfuscation.md](voice-obfuscation.md): how the answer's voice is transformed before it leaves the phone.
- [voice-capture-indicator.md](voice-capture-indicator.md): the live microphone indicator.
