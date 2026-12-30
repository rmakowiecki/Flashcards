import * as admin from "firebase-admin";
import * as functionsV1 from "firebase-functions/v1";
import { onCall, HttpsError } from "firebase-functions/v2/https";
import { defineInt, defineSecret } from "firebase-functions/params";
import { countDailyVoiceAnswer } from "./lib/dailyVoiceLimit";
import { grantPremiumToNewUser, requirePremiumCaller } from "./lib/entitlement";
import { transcribeWithElevenLabsScribe } from "./lib/elevenlabs";
import { sanitizeTranscript, gradeSanitizedTranscript } from "./lib/grading";
import { handleDeleteAccountCall } from "./lib/deleteAccount";
import { RequestDeadline } from "./lib/requestDeadline";
import { handleSubmitBugReportCall } from "./lib/submitBugReport";
import { handleSubmitStudySessionCall } from "./lib/submitStudySession";

admin.initializeApp();

const elevenLabsApiKey = defineSecret("ELEVENLABS_API_KEY");
// Answers one User may have graded per UTC day (ADR-0080); `dailyVoiceLimit` on a Premium record overrides it.
const dailyVoiceLimit = defineInt("DAILY_VOICE_LIMIT", { default: 100 });

const RUNTIME_OPTIONS = {
  region: "us-central1",
  // Below the Android SDK's default callable timeout (70 s), so a callable that keeps the default
  // never sees the SDK give up while the function still runs.
  timeoutSeconds: 60,
  memory: "512MiB" as const,
};

// Guard against oversized uploads before allocating a decode buffer or paying for downstream STT.
// A base64 string is ~4/3 the byte size it decodes to, so this caps decoded audio at ~10 MiB —
// comfortably above any legitimate short spoken answer.
const MAX_AUDIO_BASE64_LENGTH = 14_000_000;

// The client gives the whole voice-grading call 20 s. Each step has its own limit, and the steps
// together stop at 19 s, so a slow service ends in an error the client reads as a service failure
// just before the client's own timeout would call it a lost connection. A cold start is outside
// this budget but inside the client's.
const TRANSCRIPTION_TIMEOUT_MS = 15_000;
const LLM_CALL_TIMEOUT_MS = 15_000;
const VOICE_GRADING_DEADLINE_MS = 19_000;
const VOICE_GRADING_TIMEOUT_SECONDS = 20;

interface TranscribeAndGradeRequest {
  card_id?: string;
  question?: string;
  expected_answer?: string;
  /** Optional hand-written spoken form of the expected answer, used to word the spoken feedback. */
  spoken_answer?: string;
  audio_base64?: string;
}

interface TranscribeAndGradeChunk {
  sanitized_transcript: string;
}

/**
 * Terminal result. Full mode (question + expected_answer present) returns
 * `{ grade, feedback, spoken_feedback }` (see `GradeResult`); debug mode (both absent) returns an empty object — the grade LLM never runs because there is
 * structurally nothing to grade (ADR-0029 §3).
 */
interface TranscribeAndGradeResult {
  grade?: number;
  feedback?: string;
  spoken_feedback?: string;
}

/**
 * Streaming callable (ADR-0028 + ADR-0029): one client request, two ordered results over the same
 * connection — `response.sendChunk({ sanitized_transcript })` as soon as STT + sanitize finish,
 * then the terminal `Result`. The mode is inferred from the payload, not a flag (ADR-0029 §3):
 *   - `audio_base64` is always required.
 *   - `question` + `expected_answer` are both-or-neither; exactly one present → `invalid-argument`.
 *   - `spoken_answer` is optional and only read in full mode.
 *   - Full mode (both present): terminal `{ grade, feedback, spoken_feedback }`.
 *   - Debug mode (both absent): terminal `{}`; grade LLM skipped.
 * Must be `onCall`, not `onRequest` — that's what gives streaming (`request.acceptsStreaming`,
 * `response.sendChunk`) and automatic Firebase Auth ID-token verification (`request.auth`).
 */
export const transcribeAndGradeSpokenAnswer = onCall<
  TranscribeAndGradeRequest,
  Promise<TranscribeAndGradeResult>,
  TranscribeAndGradeChunk
>(
  {
    ...RUNTIME_OPTIONS,
    timeoutSeconds: VOICE_GRADING_TIMEOUT_SECONDS,
    secrets: [elevenLabsApiKey],
    // The only callable that spends money on every call, so the only one that rejects a call without a
    // valid App Check token (ADR-0076).
    enforceAppCheck: true,
  },
  async (request, response) => {
    const deadline = new RequestDeadline(VOICE_GRADING_DEADLINE_MS);
    const uid = await requirePremiumCaller(admin.auth(), admin.firestore(), request);

    const {
      question,
      expected_answer: expectedAnswer,
      spoken_answer: spokenAnswer,
      audio_base64: audioBase64,
    } = request.data;
    if (typeof audioBase64 !== "string" || audioBase64.length === 0) {
      throw new HttpsError("invalid-argument", "Missing or invalid audio_base64");
    }
    if (audioBase64.length > MAX_AUDIO_BASE64_LENGTH) {
      throw new HttpsError("invalid-argument", "audio_base64 exceeds the maximum allowed size");
    }
    // Mode is inferred from field presence, not truthiness: a field sent as an empty (or
    // non-string) value is a malformed request, not a signal to skip grading (ADR-0029 §3).
    const hasQuestion = question !== undefined;
    const hasExpectedAnswer = expectedAnswer !== undefined;
    if (hasQuestion !== hasExpectedAnswer) {
      throw new HttpsError(
        "invalid-argument",
        "question and expected_answer are both-or-neither",
      );
    }
    if (hasQuestion) {
      if (typeof question !== "string" || question.trim().length === 0) {
        throw new HttpsError("invalid-argument", "question must be a non-empty string");
      }
      if (typeof expectedAnswer !== "string" || expectedAnswer.trim().length === 0) {
        throw new HttpsError("invalid-argument", "expected_answer must be a non-empty string");
      }
      if (spokenAnswer !== undefined && (typeof spokenAnswer !== "string" || spokenAnswer.trim().length === 0)) {
        throw new HttpsError("invalid-argument", "spoken_answer must be a non-empty string when present");
      }
    }

    const wavBuffer = Buffer.from(audioBase64, "base64");
    if (wavBuffer.length === 0) {
      throw new HttpsError("invalid-argument", "audio_base64 did not decode to any audio");
    }
    await countDailyVoiceAnswer(admin.firestore(), uid, dailyVoiceLimit.value());
    const rawTranscript = await transcribeWithElevenLabsScribe(
      wavBuffer,
      elevenLabsApiKey.value(),
      deadline.stepTimeoutMs(TRANSCRIPTION_TIMEOUT_MS),
    );
    const sanitizedTranscript = await sanitizeTranscript(
      rawTranscript,
      deadline.stepTimeoutMs(LLM_CALL_TIMEOUT_MS),
    );
    await response?.sendChunk({ sanitized_transcript: sanitizedTranscript });

    if (!hasQuestion) {
      return {};
    }
    const grade = await gradeSanitizedTranscript(
      question!,
      expectedAnswer!,
      spokenAnswer,
      sanitizedTranscript,
      deadline.stepTimeoutMs(LLM_CALL_TIMEOUT_MS),
    );
    return { grade: grade.gradePercent, feedback: grade.feedback, spoken_feedback: grade.spokenFeedback };
  },
);

/**
 * Server-authoritative session commit. Replaces the client-side write path
 * (`CommitStudySessionUseCase` / `StudySessionRemoteDataSource`): the client submits what happened
 * during a session, and this function is the sole place that computes and writes its XP, level and
 * progress. Named "submit", not "report" — this codebase's curation feature already owns "report" for
 * a flagged-content signal, so a finished session is submitted, never reported. The wrapper stays thin:
 * the revoked-token guard, payload validation, transaction and scoring logic live in
 * `lib/authGuard.ts`, `lib/submitStudySession.ts` and `lib/xpScoring.ts`, where they can be tested
 * directly without going through this `onCall` wrapper. Returns nothing on success.
 */
export const submitStudySession = onCall<unknown, Promise<void>>(RUNTIME_OPTIONS, (request) =>
  handleSubmitStudySessionCall(admin.auth(), admin.firestore(), request),
);

/**
 * The sole writer of Bug Reports (ADR-0058): no client can read or write `bugReports` directly. The
 * wrapper stays thin: the revoked-token guard, validation, the per-User rate limit and the write live
 * in `lib/submitBugReport.ts`, where they are tested against the emulators. Returns nothing on success.
 */
export const submitBugReport = onCall<unknown, Promise<void>>(RUNTIME_OPTIONS, (request) =>
  handleSubmitBugReportCall(admin.auth(), admin.firestore(), request),
);

/**
 * Account Deletion (ADR-0059): erases the caller's Bug Reports, everything under `users/{uid}` and
 * their Auth user. Takes no payload and returns nothing. The wrapper stays thin: the revoked-token
 * guard and the ordered, retryable deletion steps live in `lib/deleteAccount.ts`, where they are tested
 * against the emulators.
 */
export const deleteAccount = onCall<unknown, Promise<void>>(RUNTIME_OPTIONS, (request) =>
  handleDeleteAccountCall(admin.auth(), admin.firestore(), request),
);

/**
 * The temporary Premium auto-grant (ADR-0071): every new Auth user, a Guest included, gets Premium.
 * A 1st-gen Auth trigger, because 2nd gen has no non-blocking Auth triggers and the blocking ones need
 * Identity Platform. No app code calls or names it, so deleting it needs no app release. A Guest's
 * grant unlocks nothing until it links Google or GitHub (`requirePremiumCaller`). A failed grant is
 * retried, so a transient Firestore error never leaves a new user without Premium.
 */
export const grantPremiumOnUserCreate = functionsV1
  .runWith({ failurePolicy: true })
  .region(RUNTIME_OPTIONS.region)
  .auth.user()
  .onCreate((user) => grantPremiumToNewUser(admin.auth(), admin.firestore(), user.uid));
