# Cloud Functions

The app's server side: four `onCall` callables and one Auth trigger. `transcribeAndGradeSpokenAnswer`
serves Voice Answering (design in `docs/design/voice-answering.md`, shape in
`docs/adr/0024-voice-grading-cloud-function-proxy.md` and
`docs/adr/0029-voice-grading-two-callables-payload-inferred-debug-mode.md`). `submitStudySession`
records a finished session (`docs/design/session-submission.md`), `submitBugReport` stores a Bug
Report (ADR-0058) and `deleteAccount` runs Account Deletion (ADR-0059). `grantPremiumOnUserCreate`
is the temporary Premium auto-grant (ADR-0071); no app code calls it.
This file is the practical "how to set it up / how it works" reference; the ADRs are the "why".

## Project

Firebase project: `flashcards-8ad6d` (see `.firebaserc` at repo root). Region: `us-central1` for
every function (`RUNTIME_OPTIONS.region` in `src/index.ts`).

## Transport

Every function is a Firebase **`onCall` callable** (ADR-0029) — not REST `onRequest`. The Android
client talks to them via the Firebase Functions SDK (`FirebaseFunctions.getHttpsCallable(name)`),
which resolves the endpoint from the initialized `FirebaseApp` (`google-services.json`) and attaches
the caller's Firebase ID token automatically. There is **no** `VOICE_GRADING_BASE_URL`, no Retrofit,
and no `Authorization` header to manage by hand — `request.auth` is populated (and verified) by the
callable runtime, or the call is rejected `unauthenticated` before any code runs.

## App Check

The app attaches a Firebase App Check token to every callable request (ADR-0076): Play Integrity in
release builds, a debug token in debug and profiling builds. Only `transcribeAndGradeSpokenAnswer`
enforces it (`enforceAppCheck` in its options): a call without a valid token is rejected as
`unauthenticated` before the handler runs. The other callables accept such a call and only log the
verdict. To lift enforcement, remove `enforceAppCheck` and redeploy the functions; no app release is
needed. The `onCall` runtime, not our code, logs each
request's verdict (`app: "VALID"`, `"MISSING"` or `"INVALID"`) in the Cloud Functions logs. Passed
checks log at DEBUG severity, so include DEBUG in the Logs Explorer severity filter. The runtime
logs "Callable request verification failed" only when the App Check token or the Auth token is
`INVALID`: a call with no App Check token (`MISSING`) and a valid or missing Auth token, such as one
from a build without App Check, logs "Callable request verification passed" and is still rejected
with HTTP 401 by `transcribeAndGradeSpokenAnswer`. To find App Check rejections, filter that
function's logs on `jsonPayload.verifications.app!="VALID"`, not on the message. That filter leaves out calls with a valid App Check token rejected for an `INVALID`
Auth token.

**Registering a debug token** (once per debug or profiling install):

1. Install a debug or profiling build and launch it once.
2. Run `adb logcat | grep "Firebase App Check debug token"` and copy the token after
   `Firebase App Check debug token:`. The same log entry prints a ready
   `firebase appcheck:debugtokens:create` command, an alternative to step 3.
3. Firebase console → App Check → Apps → `com.rossomak.flashcards.debug` → ⋮ → Manage debug tokens →
   Add debug token. Name it after the device.

Debug and profiling builds share the `.debug` package and the token, and App Distribution updates
keep it. Register again after an uninstall, a "clear data" or on a new device or emulator.

**Release setup** (once, after the first Play upload):

1. Play Console → Test and release → App integrity → Play Integrity API: link the Cloud project of
   this Firebase project.
2. Firebase console → App Check → Apps → `com.rossomak.flashcards`: register the Play Integrity
   provider with the Play app-signing SHA-256, and set device integrity to `MEETS_DEVICE_INTEGRITY`.

See the [Firebase setup guide](https://firebase.google.com/docs/app-check/android/play-integrity-provider).
Release builds then attest only when Google Play recognizes the copy and the device meets device
integrity, so test them through a Play track on a real device.

## Layout

```
functions/
  package.json / tsconfig.json      — Node 22, TypeScript, strict
  src/index.ts                      — the 4 exported onCall functions and the Auth trigger
  src/lib/entitlement.ts            — Premium: the record read, the paid-callable guard (requirePremiumCaller) and the auto-grant
  src/lib/elevenlabs.ts             — ElevenLabs Scribe STT call
  src/lib/grading.ts                — Vertex AI Gemini sanitize + grade calls
  src/lib/httpError.ts              — HttpError(statusCode, message) thrown by elevenlabs/grading libs
  src/lib/xpScoring.ts              — pure XP/level calculation, mirrored by the client's SessionXpCalculation.kt
  src/lib/authGuard.ts              — requireActiveSession: revoked/deleted-caller guard for writing callables (ADR-0064)
  src/lib/submitStudySession.ts     — validation + the session-commit transaction
  src/lib/submitBugReport.ts        — Bug Report validation, per-User rate limit and write (ADR-0058)
  src/lib/deleteAccount.ts          — Account Deletion: Bug Reports, users/{uid} and the Auth user, in a retryable order (ADR-0059)
  src/lib/requestValidation.ts      — shared field checks for the callables' request validators
  src/lib/*.test.ts                 — emulator-backed tests for the above (see "Local iteration" below)
```

`admin.initializeApp()` runs once at module load in `index.ts` (Application Default Credentials —
no service account key needed inside the deployed function itself; that's only used locally for
the Admin SDK scripts under `scripts/seed/` and one-off setup commands below).

## Function contract

The voice callables are called from `core/data/.../source/FirebaseVoiceGradingRemoteDataSource.kt`.

### Premium

There is no entitlement callable: the app reads its own `users/{uid}/entitlement/premium` record
through a Firestore listener (owner-read-only rule, ADR-0070), and every server function that needs
Premium reads the record directly.

- **`requirePremiumCaller`** (`lib/entitlement.ts`) guards every paid callable: the revoked-token
  guard, then a refusal of any Guest (an Auth user with no provider data, read from the user record,
  not the ID token), then the record's `isPremium`. A caller whose session is no longer active is
  refused as `unauthenticated`; the Guest and Premium refusals are `permission-denied`.
- **`grantPremiumOnUserCreate`** is a 1st-gen Auth `onCreate` trigger (2nd gen has no non-blocking
  Auth triggers, and blocking ones need Identity Platform). It creates the record with
  `{ isPremium: true, source: "auto-grant", grantedAt }` for every new Auth user, a Guest included,
  so the grant survives the Guest linking Google or GitHub. It uses `create()`, so an existing record
  is never overwritten. A failed grant is retried, and a grant that runs after its Auth user is gone
  writes nothing, so it never recreates data for a deleted account. Temporary (ADR-0071): deleting it
  needs no app release.

### `transcribeAndGradeSpokenAnswer`

STT + sanitize (+ grade), streamed over one connection (ADR-0028): `response.sendChunk({ sanitized_transcript })`
as soon as STT + sanitize finish, then a terminal `Result`. **The mode is inferred from the payload,
not a flag** (ADR-0029 §3):

| Payload | Terminal `Result` | Grade LLM |
|---|---|---|
| `audio_base64` + `question` + `expected_answer` (full mode) | `{ grade, feedback }` | runs |
| `audio_base64` only (debug mode) | `{}` (empty) | skipped |

Rules enforced server-side:
- `audio_base64` is **always** required → `invalid-argument` if missing.
- `question` + `expected_answer` are **both-or-neither** → exactly one present is `invalid-argument`.
- The caller must be Premium and not a Guest (`requirePremiumCaller`) → `permission-denied` (mapped client-side to `VoiceGradingEntitlementException`).

`card_id` is accepted but unused server-side. Neither this function nor the client stores the
transcript or the grade: the client turns the grade into a Rating, and only the session's Ratings
reach the server, through `submitStudySession`.

The Android client surfaces the two modes as two intent-revealing methods over this one function
(ADR-0029 §4): `transcribeAndGradeSpokenAnswer(...)` (production, always grades) and
`transcribeAndSanitize(wav)` (debug, rides the same callable with no question/answer and reads only
the first streamed chunk).

### `submitStudySession`

Server-authoritative session commit. Replaces the client-side write path
(`CommitStudySessionUseCase` / `StudySessionRemoteDataSource`):
the client submits what happened during a session, and this function alone computes and writes its
XP, level and progress. Named "submit", not "report" — this codebase's curation feature already owns
"report" for a flagged-content signal, so a finished session is submitted, never reported. `index.ts`
only delegates; the real logic lives in `src/lib/submitStudySession.ts` (the revoked-token guard
from `src/lib/authGuard.ts`, then validation and the transaction) and `src/lib/xpScoring.ts` (the pure XP/level calculation, mirrored by the
client's `calculateSessionXp` in `SessionXpCalculation.kt`).

Everything happens in one Firestore transaction, keyed for idempotency on the client-generated
`sessionId`: if `sessions/{sessionId}` already exists, the call is a no-op that returns the same
result again — safe for the client's own at-least-once retry queue to call
freely. See `submitStudySession`'s own doc comment in that file for the full read/write shape.

Before anything else it rejects, with `unauthenticated`, a caller whose tokens were revoked or whose
Auth user was deleted or disabled (ADR-0064). The client's delivery worker treats that code as
transient and keeps the session queued.

## One-time setup (from a clean checkout)

All commands below run from the repo root unless noted, via `npx firebase-tools`.

1. **Install deps and typecheck**
   ```
   cd functions && npm install && npx tsc --noEmit
   ```

2. **Log in** (interactive browser OAuth — must be run by a human, not scripted)
   ```
   npx firebase-tools login
   npx firebase-tools projects:list   # confirm flashcards-8ad6d shows up, marked (current)
   ```

3. **Confirm Blaze plan.** Cloud Functions v2 (and any outbound network call — ElevenLabs, Vertex
   AI) require the pay-as-you-go Blaze plan; Spark will not deploy these.
   ```
   open "https://console.firebase.google.com/project/flashcards-8ad6d/usage/details"
   ```

4. **Enable the Vertex AI API** (needed for the Gemini grading call — one-time per project):
   ```
   open "https://console.cloud.google.com/apis/library/aiplatform.googleapis.com?project=flashcards-8ad6d"
   ```
   Click Enable. The function's own runtime service account
   (`<project-number>-compute@developer.gserviceaccount.com`, the GCP default compute SA — visible
   in the deploy output) needs `roles/aiplatform.user` to actually call Gemini. If a future deploy
   gets a Vertex AI `PERMISSION_DENIED`, that role is what to check/add first.

5. **Set the ElevenLabs API key as a secret** (never in the app, never committed — Secret Manager only):
   ```
   npx firebase-tools functions:secrets:set ELEVENLABS_API_KEY
   ```
   `src/index.ts` declares it via `defineSecret("ELEVENLABS_API_KEY")` and binds it only to
   `transcribeAndGradeSpokenAnswer` (the only function that calls ElevenLabs).

6. **Build and deploy.** Renaming/removing a deployed function is a delete + create (Firebase has no
   in-place rename), so explicitly delete the retired functions from the previous shape first:
   ```
   npx firebase-tools functions:delete gradeVoiceAnswer transcribe sanitizeAndGrade --force
   npx firebase-tools functions:delete entitlement --force   # retired by ADR-0070
   cd functions && npm run build && cd .. && npx firebase-tools deploy --only functions
   npx firebase-tools functions:list   # expect: transcribeAndGradeSpokenAnswer, submitStudySession,
                                       # submitBugReport, deleteAccount, grantPremiumOnUserCreate
   ```
   (On a truly fresh project the `functions:delete` is a harmless no-op.)

7. **Set the container-image cleanup policy** (one-time; otherwise old Cloud Build images accumulate
   storage cost forever):
   ```
   npx firebase-tools functions:artifacts:setpolicy
   ```

8. **Firestore rules and indexes.** `firestore.rules` and `firestore.indexes.json` at the repo root
   are deployed via:
   ```
   npx firebase-tools deploy --only firestore:rules,firestore:indexes
   ```
   Index builds are asynchronous: wait until every index shows `Enabled` in the Firebase console
   (Firestore → Indexes) before sending traffic to `submitBugReport`, whose rate-limit `count()`
   query fails with `FAILED_PRECONDITION` until its composite index is ready.
   **Read `docs/adr/0024`'s Consequences section before touching this file.** Any new collection
   needs its own explicit `match` block or it default-denies. Confirm real Firestore paths by
   grepping `core/data/.../source/*.kt` for `.collection(...)` before writing a rule.

9. **Premium for an account created before the auto-grant.** `grantPremiumOnUserCreate` only
   covers users created after it is deployed, and there is no backfill. For an older account, find
   the UID in `https://console.firebase.google.com/project/flashcards-8ad6d/authentication/users`,
   then create `users/{uid}/entitlement/premium` in the console with `isPremium: true` (boolean) and
   `source: "admin"`. To revoke Premium, set `isPremium` to `false`; never delete the record.

10. **Point the app at the backend.** Nothing to configure — the app resolves the backend from
    `google-services.json` (already load-bearing for Auth + Firestore). Confirm it points at
    `flashcards-8ad6d` (project number 1044553396320). Rebuild (`./gradlew assembleDebug`), open the
    debug-only 🛠️ Voice Debug tab, and test in order: transcribe + sanitize → a real study-session voice answer for the full streaming path.

### `submitBugReport`

The only writer of the top-level `bugReports` collection; security rules deny every client access
(ADR-0058). `index.ts` only delegates to `src/lib/submitBugReport.ts`, which runs the revoked-token
guard, validates the request, allows at most 10 reports per uid in a rolling 24 hours
(`resource-exhausted` past that), then adds the report with the server-set `uid`, `createdAt` and
`status: "new"`. Returns nothing on success. The rate limit's `count()` query needs the
`bugReports` (`uid`, `createdAt`) composite index in `../firestore.indexes.json`. That file also lists the
`subcategories` (`categoryId`, `order`) index already live in production, so it mirrors every deployed
composite index and an indexes deploy never finds one it doesn't know.

### `deleteAccount`

Account Deletion (ADR-0059). Takes no payload and returns nothing. `index.ts` only delegates to
`src/lib/deleteAccount.ts`, which runs the revoked-token guard, then in order: deletes the caller's Bug
Reports and recursively deletes `users/{uid}`, revokes their refresh tokens, repeats both deletes to
sweep anything a submission that passed the guard just before revocation wrote, and deletes the Auth
user. Every step is idempotent. Errors: `unauthenticated` from the guard, otherwise `internal`, logged
with the uid and the failed step.

## Local iteration

- `npm run build:watch` inside `functions/` for a standing `tsc --watch`.
- `transcribeAndGradeSpokenAnswer` has no local emulator setup (deferred, ADR-0029) — every test
  against it goes through the real deployed callable via the debug screen. Its Premium guard and the
  auto-grant are tested against the emulators in `lib/entitlement.test.ts`.
  The in-app fake/real toggles are gone — the fake now only exists as a unit-test double
  (`core/data/src/test`).
- `submitStudySession` and `submitBugReport` have real local test suites: `npm test`
  starts the Firestore and Auth emulators (`firebase emulators:exec`, reusing `../firebase.json`)
  and runs every `src/lib/*.test.ts` file against them with Node's built-in test runner. Tests call
  the lib functions directly rather than going through a running Functions emulator or an `onCall`
  HTTP round trip. The revoked-token guard reads real user records from the Auth emulator, but the
  tests build the decoded-token request `onCall` would pass, so no token minting is needed.
  `npm run test:unit` runs the same suite against whatever emulators are already listening on ports
  8080 (Firestore) and 9099 (Auth), handy for repeated runs while iterating, instead of paying
  emulator startup cost every time.

## Redeploying after a code change

```
cd functions && npm run build && cd .. && npx firebase-tools deploy --only functions
```
Firebase only actually updates functions whose source changed. Single function:
`--only functions:transcribeAndGradeSpokenAnswer`.

`functions/.env.flashcards-8ad6d` holds the functions' non-secret parameters, today only
`DAILY_VOICE_LIMIT` (ADR-0080). It is the one dotenv file `functions/.gitignore` lets through, so a
non-interactive deploy finds a value for every parameter. Change the limit there and redeploy.
Secrets never go in it: they live in Secret Manager (see below).

## Secrets and cost hygiene

- `ELEVENLABS_API_KEY` lives only in Secret Manager, bound only to `transcribeAndGradeSpokenAnswer`.
  Rotate via `functions:secrets:set` again (creates a new version; prune old versions manually).
- Set a per-key credit/usage cap on the ElevenLabs dashboard as a second line of defense.
- When ElevenLabs rejects a call because the credits are used up, `lib/elevenlabs.ts` logs
  `ELEVENLABS_QUOTA_EXHAUSTED` at ERROR severity. The free plan sends no usage emails, so a log-based
  alert on that text is the only warning. Create it once per project: Google Cloud console → Logs
  Explorer, run the query `severity>=ERROR AND "ELEVENLABS_QUOTA_EXHAUSTED"`, then Create log alert
  (under Actions), with an email notification channel and at least an hour between notifications.
- Gemini via Vertex AI bills to the project's normal billing — no separate cap beyond the
  entitlement gate and whatever budget alerts you set on the project.
- **Neither of these is a hard spend cap.** `isPremium` only gates *access* — a premium account can
  still call the grading function without bound — and GCP budget alerts only *notify*, they never
  stop billing or halt traffic. Before opening this to real users, add per-user request quotas / rate
  limiting (and, ideally, an ElevenLabs hard credit cap) as the actual abuse-and-spend controls.
