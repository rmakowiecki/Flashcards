# Daily Voice Limit counted on the server per UTC day

> Status: accepted

## Context

Every graded answer pays for ElevenLabs Scribe and two Gemini calls on Vertex AI. App Check
([ADR-0076](0076-app-check-on-the-callables.md)) stops calls from outside the app, but nothing limited
how many answers one User could have graded, and every new account gets Premium
([ADR-0071](0071-premium-auto-granted-on-auth-user-creation.md)). One User could run up the bill.

## Decision

**A Daily Voice Limit per User, enforced by `transcribeAndGradeSpokenAnswer`.** The default is 100
answers per day, a `defineInt` parameter changed by redeploying. An admin can give one User their own
limit as `dailyVoiceLimit` on their Premium record.

**Counted before the paid calls, after every free check.** The count runs in one Firestore transaction
after App Check, the Premium check and the payload checks, and before transcription. A refused caller is
never counted. An answer whose grading later fails still counts, since its cost may already be spent.
The transaction stops two concurrent answers from both taking the last one, so no per-minute rate limit
is needed. The stored day never moves back: an answer that read the clock before midnight but commits
after one from the new day counts on the new day.

**The day is UTC, known only to the server.** The app sends no day or timezone, so there is nothing to
trust or forge. The notice says "tomorrow" and names no time.

**The counter is a document the User can read.** `users/{uid}/usage/voiceGrading` holds `{day, count,
limit}`, written only by the function. The Preview Study Session Screen reads it on Start, after the
Premium check, and switches a User at the limit to manual rating. A read that fails or times out starts
Voice Answering anyway: the server still decides.

**Mid-session, the limit pauses Voice Answering; it never switches delivery.** The function rejects with
`resource-exhausted`. On the streamed call the SDK reports every server error as `INTERNAL`, so the app
reads the status from the error's details. It maps it to its own grading result, `VoiceAnswerGradingEvent.DailyLimitReached`,
not to a grading failure, so it is the one refusal whose cause is told to the User. Voice answering pauses on the current card, like a microphone
failure: no re-insertion, no Attempt used, no change to the in-a-row counts. Play asks the server again.
A session's delivery stays fixed ([ADR-0030](0030-preview-session-settings-sheet.md)).

## Alternatives considered

- **Count only graded answers, after the paid calls.** A failing answer would cost money without being
  counted, and two transactions per answer would be needed.
- **The device's local day.** The server cannot verify a timezone the app sends, and a User could shift
  it to reset the limit.
- **Ask the server on Preview through a callable.** One more cold-startable function on the Start path,
  for a value a direct read gives.
- **Fall back to manual rating mid-session.** Breaks the fixed-delivery rule, and a User with the phone in
  a pocket could not rate by hand anyway.

## Consequences

- A limit raised mid-day does not reach Users already at the old one: a refused answer writes nothing,
  so their counter keeps the old `limit` and Preview keeps switching them to manual until the next UTC
  day. An admin raising one User's limit edits `limit` on their counter too. A redeploy raising the
  default is accepted as is: those Users get voice answering back at midnight UTC.
- A limit lowered below a User's count, or set to 0 before they have a counter, is not seen by Preview.
  Their first answer is refused mid-session and voice answering pauses.
- The debug voice tab's transcribe-only calls count, since they reach the same paid services.
- Every graded answer costs one extra transaction with two reads and one write.
- The transaction checks Premium again on the record it already reads, and writes nothing without it.
  An answer that passed the Premium check just before Account Deletion removed the record cannot then
  recreate the counter for a deleted User, and an answer whose Premium was revoked mid-call is refused.
