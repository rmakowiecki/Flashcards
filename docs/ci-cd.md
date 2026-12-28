# CI/CD (Bitrise)

Operational reference for the Bitrise pipeline. Rationale and alternatives considered: [ADR-0032](adr/0032-bitrise-cicd-gitflow.md). This doc changes as the pipeline evolves (e.g. the Play Store step, not built yet) — the ADR does not.

## Workflows

Which branch holds what, and how a release and a hotfix move between branches: [release-flow.md](release-flow.md).

| Event | Workflow | What runs |
|---|---|---|
| PR into `develop`, `main` or `release/*` | `pr-check` | `./gradlew staticAnalysis`, `./gradlew test` and the website build. Required GitHub status check — merge is blocked on failure. Branch protection requires the PR to be up to date with base and disallows admin bypass, so there is no separate post-merge check. |
| PR into `develop`, `main` or `release/*`, or push to `develop`, touching `functions/`, `firestore-tests/`, `firestore.rules`, `firebase.json` or `bitrise.yml` | `backend-check` | Cloud Functions unit tests and Firestore rules tests against the emulators. Reports its own status, `ci/bitrise/<app-id>/backend-check`, so it cannot replace the required `pr-check` status. It is not a required check: a PR that touches those files can merge with it failing, so read it before merging. |
| Push to `release/*` | *(planned)* | Will build a signed release AAB and upload it to the Play internal track (ADR-0077). Until then each candidate is built locally from the release branch head and uploaded by hand. |

No instrumented (`androidTest`) tests exist yet, so no emulator step is configured. Add one to `pr-check` if/when instrumented tests land.

## Secrets / Generic File Storage (Bitrise)

| Name | Type | Purpose |
|---|---|---|
| `google-services.json` | Generic File Storage | Firebase config for the Android app. Contains both the release app (`com.rossomak.flashcards`) and debug app (`com.rossomak.flashcards.debug`) entries. Gitignored, per-dev/CI. |
| `release.keystore` | Generic File Storage | Release signing key, which is the Play upload key: Google Play re-signs the published app with its own app-signing key (Play App Signing). **Not stored in Bitrise at the moment**: the previous key and its secrets were deleted when the upload key was rotated (see [Upload key rotation](#upload-key-rotation)). Upload the current keystore and the `RELEASE_*` secrets below together with the planned `release/*` workflow. Back it up outside Bitrise too (password manager): a lost upload key can be reset through Play Console, but that takes days and blocks every upload meanwhile. |
| `RELEASE_STORE_FILE` | Secret env var / Gradle `-P` | Path to `release.keystore` once placed on the CI runner. |
| `RELEASE_STORE_PASSWORD` | Secret env var | Release keystore store password. |
| `RELEASE_KEY_ALIAS` | Secret env var | Release key alias (`flashcards-upload`). |
| `RELEASE_KEY_PASSWORD` | Secret env var | Release key password. Same value as `RELEASE_STORE_PASSWORD` — keystore is PKCS12, which requires store and key password to match. |
| `GOOGLE_WEB_CLIENT_ID` | Secret env var | Currently only in local `local.properties`; needed in CI for the same `buildConfigField`. |

## Versioning

`versionCode` is the commit count, and `versionName` is the hand-edited `MAJOR.MINOR.PATCH` in `app/build.gradle.kts`, with a build-type suffix and the commit count on debug and profiling builds (`0.2.0-debug.2450`). When to bump which number: [release-flow.md](release-flow.md#versions). The Debug tab's hub shows the version name and code and the short commit SHA (`BuildConfig.GIT_SHORT_SHA`) under its title while the app bar is expanded.

## Signing

- `app/build.gradle.kts` `signingConfigs.release` reads `storeFile`/`storePassword`/`keyAlias`/`keyPassword` via a `releaseSigningProperty()` helper: Gradle `-P` flags first (what Bitrise passes), falling back to `local.properties` (what local dev uses, same pattern as `GOOGLE_WEB_CLIENT_ID`). No repo-committed defaults either way — `assembleRelease` without either source set will fail by design.
- Debug builds use the default debug keystore (unchanged, no setup needed).
- **If the release keystore is ever regenerated**, its new SHA-1 must be registered in the Firebase console (Project settings → Your apps → `com.rossomak.flashcards`) and the old one removed, or Google Sign-In (`feature:auth`) breaks on locally installed release-signed builds. Installs from Google Play are signed with the Play app-signing key, whose fingerprints are registered separately (see below).

## Upload key rotation

The upload key was rotated in December 2026 after the development machine that held it was compromised. The keys that sign installs were never on that machine: Google generated them, and none matched the old upload key. To rotate again:

1. On a machine known to be clean (a fresh or reinstalled one, never the one that held the old key), generate a new PKCS12 keystore outside the repo with an RSA key of at least 2048 bits, which Play requires for upload keys (`keytool -genkeypair -storetype PKCS12 -keyalg RSA -keysize 4096 ...`). Use the same store and key password, and back both up in the password manager. The same holds for every machine that later holds the keystore or its password, such as the one that signs release builds through `local.properties`. If the new key may have been exposed, before or after it became valid, request another reset from a clean machine.
2. Export its certificate with `keytool -export -rfc -keystore <keystore> -alias <alias> -file upload_certificate.pem`.
3. Play Console → Test and release → App integrity → App signing → Upload key → Request reset. Pick the reason and upload the PEM. The new key becomes valid about two days later; the console shows the exact time, and Play does not accept uploads signed with the new key before then.
4. Point `RELEASE_*` in `local.properties` at the new keystore, and replace the keystore and secrets in Bitrise if they are stored there.
5. Swap the upload key's SHA-1 in Firebase (see [Signing](#signing)).

## Debug/release package split

- `buildTypes.debug` sets `applicationIdSuffix = ".debug"`, so debug installs as `com.rossomak.flashcards.debug` alongside a release install of `com.rossomak.flashcards` on the same device — same signing-cert mismatch that would otherwise block co-installing them is sidestepped by using distinct package names instead.
- This requires **two Firebase Android apps** under the one Firebase project: `com.rossomak.flashcards` (release, pre-existing) and `com.rossomak.flashcards.debug` (added for this). Each needs its own SHA-1 registered against it in the Firebase console. The release app also needs the Play app-signing SHA-1 and SHA-256, for sign-in and App Check's Play Integrity provider (ADR-0076). The app-signing key is a quantum-ready hybrid key, so Play lists a classical and a post-quantum key, plus the previous classical key that older Android versions still recognize: register the SHA-1 and SHA-256 of all three (Play Console → App signing → Copy all certificate fingerprints). After any app-signing key upgrade, add the new keys' fingerprints the same way.
- Both apps' config lives in the single `google-services.json` (keyed internally by `package_name`) — one file, no per-build-type file swapping needed.
- `app/src/debug/res/values/strings.xml` overrides `app_name` to "Flashcards Debug" so the two are visually distinguishable on-device too.

## Profiling build type

`buildTypes.profiling` exists to judge real-world performance without losing developer tools. It is initialized from release (R8 shrinking + optimization, not debuggable, so ART honors baseline profiles) with these differences:

- **Same package as debug** (`.debug` suffix) and **debug signing**, so it installs over a debug build and reuses the debug Firebase app entry and its registered SHA-1 — no extra Firebase app, no `google-services.json` change. Launcher label "Flashcards Profiling" (`app/src/profiling/res`).
- **No obfuscation** (`app/proguard-rules-profiling.pro`: `-dontobfuscate`) so stack traces and traces stay readable.
- **Profileable by shell** (`app/src/profiling/AndroidManifest.xml`) so Android Studio's profiler and Perfetto attach.
- **Logging on** (`BuildConfig.LOGGING_ENABLED`: true for debug and profiling, false for release).
- **Debug hub included**: `:debug-tools` via `profilingImplementation`, and the Debug-tab wiring in `app/src/debug/java` is added to the profiling source set. The screen showcase's activity lives there too, so `app/src/profiling/AndroidManifest.xml` declares it alongside `app/src/debug/AndroidManifest.xml`. LeakCanary, the Compose UI tooling runtime and the Showkase browser stay debug-only.
- Library modules have no profiling variant; `matchingFallbacks` resolves them to release.
- Not built by Bitrise; ship one with the WIP script below (`--variant profiling`).

Baseline profiles: `androidx.profileinstaller` is an explicit `:app` dependency, so the library-shipped profiles merged into `assets/dexopt/baseline.prof` are installed for sideloaded builds too (Firebase App Distribution, adb), not only Play installs. ART compiles them at the next background dexopt; to judge a fresh install immediately, force it:

```
adb shell cmd package compile -f -m speed-profile com.rossomak.flashcards.debug
```

## R8 keep rules

Release and profiling are minified. Firestore's reflection-based `toObject()` maps documents onto `:core:data`'s `core.data.model` classes, so `core/data/consumer-rules.pro` keeps that package's constructors and members — without it, reads silently yield default-valued objects. kotlinx-serialization and Hilt rely on their bundled rules.

## Local WIP distribution (dev-only, outside Bitrise)

The only Firebase App Distribution path — no Bitrise workflow, no git push required.
Lets a dev build the *current, possibly-uncommitted* working tree and ship
it straight to a device for a mid-feature progress check. No PR, no
review, no static analysis; just "does it compile, ship it."

- **Script**: `scripts/distribute-wip.sh [--variant debug|profiling]`
  (default `debug`). Standalone-runnable (bare terminal, cron, or the skill
  below — same behavior). Preflight (firebase CLI + service-account JSON
  present) → `./gradlew compile<Variant>Kotlin` (fail fast before wasting
  time on a full build) → `./gradlew assemble<Variant>` →
  `firebase appdistribution:distribute` to the `wip-debug` or
  `wip-profiling` tester group. Release notes name the variant alongside the
  timestamp and short commit hash. All build/upload output goes to stdout
  (no separate logfile, no status file); the last line is always one
  plain-English outcome (`SUCCESS: ...` / `FAILED: <stage> — see output
  above`) that a caller reads off the tail of that same output.
- **Skill**: `.claude/skills/distribute-wip/SKILL.md` (untracked —
  see note below) — thin wrapper, no business logic: runs the script via
  `Bash(run_in_background: true)` so the calling session is never blocked
  on the multi-minute Gradle build, then tails the background output for
  the final `SUCCESS:`/`FAILED:` line and relays it verbatim via
  `PushNotification` + in-session.
- Both variants use the debug signing and the `.debug`-suffixed package,
  authenticate with the local
  `firebase-app-distribution-service-account.json`, and upload to their own
  tester groups (`wip-debug` / `wip-profiling`).
- WIP snapshots get no versioning of their own — the distinguishing marker
  between them is the Firebase release notes (timestamp + short commit
  hash); the build type shows in the `versionNameSuffix` and on the Debug
  tab's hub.
- Install path: Firebase's tester client, **Firebase App Tester** (not on
  Play Store — sideloaded via the tester-invite link itself). One-time
  per device; subsequent `wip-debug` uploads notify inside that same app.
- Uploads always run as the service account, whatever the local login
  state: the script hands the firebase CLI a throwaway config dir, so a
  personal `firebase login` (which the CLI would otherwise prefer) and a
  `FIREBASE_TOKEN` are both ignored for the upload.
- One-time setup: `firebase-tools` CLI; a personal `firebase login` is only
  needed for managing tester groups, not for uploading. Create the tester
  groups with
  `firebase appdistribution:groups:create "wip-debug" wip-debug` and
  `firebase appdistribution:groups:create "wip-profiling" wip-profiling`
  (`firebase-tools` ≥15.29).
- The skill file above (`.claude/skills/distribute-wip/SKILL.md`) is
  local-only by design — `.claude/` is gitignored repo-wide, so it never
  reaches git and won't exist for a fresh clone. The script itself is
  fully standalone and doesn't need it; a new dev who wants the skill too
  copies that one file by hand (e.g. from another dev, or recreates it
  from this doc).

## GitHub integration

- Bitrise GitHub App installed on `rmakowiecki/Flashcards`.
- `develop` is the GitHub default branch, and the Bitrise app's default branch (Project settings → Repository) is `develop` too. Triggers in `bitrise.yml` name their branches and do not depend on it.
- Branch protection on `develop`, `main` and `release/*`: pull requests only, `pr-check` status check required before merge, up to date with base, no admin bypass. `release/*` branches may be created and deleted. The required check is the Bitrise status `ci/bitrise/<app-id>/pr`, the same on every branch. If Bitrise is down, merges stay blocked until it recovers; do not remove the requirement to get around an outage.
- Merge commits only: squash and rebase merges are disabled for the repository, since the commit count is the `versionCode`.
- `v*` tags cannot be deleted or moved.
