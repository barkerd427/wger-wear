# Testing and pinned versions

## The gate

`scripts/ci.sh` is the CI gate. It runs, in order:

1. `./gradlew -p build-logic test`
2. `./gradlew :core:test :watch:testDebugUnitTest :watch:lintDebug :watch:assembleDebug`

CI (`.github/workflows/ci.yml`, inert) runs the same steps.

Result on 2026-10-26 (clean build, `--no-build-cache`): `scripts/ci.sh` passes locally. Task 7 re-run: passes, `:core` 95 tests; fix round 1: 103. Task 8: passes, `:core` 131 (incl. account-switch fix), `:watch` unit 5; fix round 1: `:core` 136, `:watch` unit 6; fix round 2: `:core` 139, `:watch` unit 9; fix round 3: `:core` 141, `:watch` unit 17. Task 9: passes, `:core` 155, `:watch` unit 29; wear36 instrumented 28 (with the local stack and synthetic HR). Task 9 fix round 1: `:core` 171, `:watch` unit 35, wear36 instrumented 35. Fix round 2: `:core` 178, `:watch` unit 36, wear36 instrumented 36. Task 10: `:core` 187, `:watch` unit 53, wear36 instrumented 50. Task 10 fix round 1: `:core` 189, `:watch` unit 55, wear36 instrumented 57 (one pass, 0 failures, 0 skipped).

| Suite | Tests |
|---|---|
| `build-logic` `HrGateTest` | 4 passed (incl. unparsable-URL message) |
| `:core` `BuildSanityTest` | 2 passed |
| `:core` model tests (`RoutineParseTest`, `TodayResolverTest`, `KindsTest` (was `GuardsTest`), Task 6) | 13 + 9 + 11 passed |
| `:core` `WgerConnectorTest` (spike assertions kept; + two 401 tests, Task 7) | 8 passed |
| `:core` `GymStoreTest` / `StepEngineTest` / `RoutineCacheTest` (Task 7) | 11 / 4 / 7 passed |
| `:core` `PhoneSimulatorTest` (two real PowerSync clients, fake wger + sync stream, Task 7) | 5 passed |
| `:core` `HrSinkTest` / `HrContractTest` / `DownsamplerTest` / `Uuid7Test` (Task 7) | 21 / 3 / 6 / 3 passed |
| `:core` `OidcTest` / `TokenManagerTest` / `TodayReaderTest` / `AccountSwitchTest` (Task 8) | 10 / 18 / 5 / 5 passed (fix round 3) |
| `:watch` `SecureTokenStoreTest` / `KeystoreTokenStoreTest` / `KeystoreDiagnosisTest` (Robolectric, sdk 35) / `HomeUiTest` (Task 8) | 3 / 4 / 12 / 5 passed (fix round 4) |
| `:watch` `SecureTokenStoreDeviceTest` (instrumented, `wear36`, real AndroidKeyStore: round trip, corrupt keyset, lost key, app Graph launch shows Sign in, busy Keystore keeps the token file, lost key confirmed only after 60 s of `elapsedRealtime` with the real `BOOT_COUNT`, wipe removes the canary alias, missing key shows "Secure storage not ready") | 6 passed (fix round 4) |
| `:watch` `HomeScreenTest` (instrumented, `wear36`, not in the gate) | 12 passed (`connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=io.github.barkerd427.wgerwear.home.HomeScreenTest`) |
| `:core` `SessionViewModelTest` (Task 9; real in-memory PowerSync, real `GymStore` and `HrSink` against a MockEngine wger) | 36 passed (fix round 2: idle end at max(start + planned, last Continue) / last activity for every prompt exit, reopen after process death, Continue does not re-prompt, second buzz and wake-up deadlines, alarm tick ends a due rest; fix round 1: block across sign-out, stop session blocks, one-transaction stop, zone per use, read-only reopen strength/timed, timed under 1 min, timed start from the session, All done + Add set, idle end strength/timed/continue, mid-session symptoms stop, watch-ended exercise, released waits) |
| `:core` `TokenManagerTest` (+ `busySinceComesFromTheElapsedClockNotTheWallClock`, Task 9) | 19 passed |
| `:watch` `TalkCopyParityTest` (was `SafetyCopyParityTest`; Robolectric: every `talk.xml` value equals `src/test/resources/watch_copy.json`, a verbatim copy of family-assistant `tests/fixtures/watch_copy.json`) / `ExerciseTypeTest` / `HomeUiTest` (+ elapsed-clock reset rule) / `HrPlanTest` (takeover asks, leftover only ours, permissions; round 2: without-HR re-check) | 2 / 2 / 6 / 7 passed |
| `:watch` instrumented, Task 9 (`wear36`; `SetScreenTest` was replaced in 0.2.0 by `ExercisePageTest`): `SessionServiceTest` (foreground service `types=0x00000100` (health) with the ongoing notification until finish; sign-out mid-session ends it before the clear; no permission -> Heart rate off, no service, still logs; Start idempotent; round 2: an `ELAPSED_WAKEUP` alarm is pending while the session runs and gone after finish, the idle prompt posts a notification with Continue / Finish and Continue clears it) / `SessionScreensTest` (two-tap finish, Add set, takeover question, timed Heart rate off; W1 adds `idlePromptOffersContinueAndFinishOnly`, `timedScreenSaysHeartRateOffAndFinishesInTwoTaps`) / `SyntheticHrTest` (through `SessionController`) | 2 / 5 / 4 / 1 passed |
| `:core` `RecordHrViewModelTest` (Task 10; real in-memory PowerSync + real `HrSink` on a MockEngine wger) | 9 passed |
| `:watch` `TodayTileRendererTest` (one case per tile state, refresh rule, start_today rule, ProtoLayout) / `TileClientTest` (tiles-testing `TestTileClient`, Robolectric) / `RecordHrCopyTest` (stage minutes = fixture, talk_safety, no "keep going" in any string or source) | 12 / 1 / 4 passed |
| `:watch` instrumented, Task 10 (`wear36`): `TileSmokeTest` (service request path + platform `tiles-renderer`; tile follows the account) / `RecordHrScreenTest` (Stop displayed on every running screen; W1 adds `stopShowsTalkSafetyAndOnlyClose`) / `RecordHrServiceTest` (foreground + Stop, sign-out ends it, never with a session; the symptom block test was removed in W1) / `SyntheticTalkTestTest` (60 s WALK: buffered 59 one-second rows, wger 60 `talk_test` rows, session null) | 2 / 8 / 4 / 1 passed |
| Task 10 fix round 1: `:core` `RecordHrViewModelTest` 11 (cap at max stages + 2 min, neutral "Recording saved", HR-unavailable end, rows are `talk_test` without session); `:watch` `TodayTileRendererTest` 13 (sync throttle), `RecordHrCopyTest` 5 (`max_stages` parity with `src/test/resources/talk_test_protocol.toml`, verbatim from parameters.toml); wear36 `HrDrainTest` 2 (the final batch survives Stop and Finish; fails with the old cancel-first order), `TileStartTest` 2 (`start_today` opened the start check with nothing written, W1: `startTodayOpensTheSetScreen`; a relaunch from recents opens nothing), `RecordHrServiceTest` 6 (+ signed out opens nothing, HR start failure ends cleanly), `RecordHrScreenTest` 8 | all passed |
| `:watch:lintDebug` | 0 errors, 5 warnings (`MissingApplicationIcon`, `UseTomlInstead` for the build-logic classpath, `UseKtx` for `Uri.parse`; Task 10: `IconLocation` and `SquareAndRoundTilePreviews` because the plan fixes the preview at `res/drawable/tile_preview.png`), no baseline |
| `:watch:assembleDebug` | `watch-debug.apk`, 56.0 MB (Task 10; 49.9 MB in Task 9) |

Configuration cache (W-14): the e2e tokens (`WGER_TEST_*`, `WGER_E2E_*`) are read only when the requested
tasks include an instrumented-test task, and `connected*AndroidTest` tasks are marked
`notCompatibleWithConfigurationCache`, so a configuration-cache entry never holds them.

## 0.2.1 gate (2026-11-25)

`scripts/ci.sh` passes at the 0.2.1 release commit: `build-logic` 7 tests, `:core` 344, `:watch` unit 161 (0
failures, 0 skipped), `:watch:lintDebug` and `:watch:assembleDebug` pass.

The full instrumented suite (`scripts/emulator-tests.sh`, no local stack) ran once on `wear36` from a cold boot
(`-no-snapshot-load`, `ANDROID_SERIAL` pinned to the emulator, never the real watch): 453 tests, 0 failures, 13
skipped (the synthetic-stack and `WatchE2eTest` tests, which need the local stack). That includes
`UploadNoticeTest.noNoticeWhileTheAppIsInFront`, which passed.

After the final-review fixes (the end screen waits for the Finish-time heart rate, a talk-test Stop without the
service kicks an upload, the hold's read and end steps are bounded): `scripts/ci.sh` passes with `:core` 344,
`:watch` unit 165 (0 failures); the full instrumented suite on `wear36` (serial pinned) ran 458 tests, 0 failures,
13 skipped (the same local-stack tests). New: `UploadTextTest` (4), `SessionServiceTest` (4: the heart rate is not
recorded until Finish returns, none without heart rate, a hanging poll read and a hanging end step still end the
hold), `RecordHrServiceTest` (1: a Stop without the service asks for an upload).

After the syncing-delay fix (a run that reuses the session's held connection no longer waits for a checkpoint, so
it does not hold the sync lock for its 60 s budget): `scripts/ci.sh` passes with `:core` 344, `:watch` unit 168
(`ConnectAndCatchUpTest`, 3: a held connection neither connects nor waits, a fresh one connects then waits, that
wait is bounded by the budget); the full instrumented suite on `wear36` (serial pinned) ran 459 tests, 0 failures,
13 skipped (the same local-stack tests). New: `SyncRunTest.aRunOnTheSessionsConnectionDoesNotWaitForACheckpointAndFreesTheLock`
(1: a caught-up held connection returns in under 10 s and frees the lock; before the fix it took 60 s).

## Emulator suite (Task 9)

`scripts/emulator-tests.sh` runs `:watch:connectedDebugAndroidTest` on `wear36` with Health Services
synthetic heart rate on (`whs.USE_SYNTHETIC_PROVIDERS`, `whs.synthetic.user.START_RUNNING`; always
reset to `STOP_EXERCISE` + `USE_SENSOR_PROVIDERS` afterwards). With `WGER_E2E_ENV=<watch-e2e .env>`
it signs the `watchtest` user in on the local wger stack (`scripts/e2e_token.py`, device grant,
local hosts only) and hands the token to `SyntheticHrTest` through `WGER_TEST_ACCESS_TOKEN`
(read by `watch/build.gradle.kts` into the instrumentation arguments; never printed, never on a
command line). Without it `SyntheticHrTest` is skipped.

Run 2026-10-26 (family-assistant `scripts/watch-e2e`, `WGER_SITE_URL=http://10.0.2.2:8000 ./up.sh`,
image `wger-local:2.7.0-device`): 28 tests, 0 failures, 0 skipped. `SyntheticHrTest`: a 60 s STRENGTH
session (WEIGHTLIFTING) received 59 samples (60–150 bpm), `hr_buffer` held 12 closed 5 s buckets
before finish (each with an `external_id`), 13 after the flush, and wger then had exactly those 13
`external_id`s as `source=device` rows with `extra_data.session` = the session; `hr_buffer` was empty.

Fix round 1 run (2026-10-26, same stack): 35 tests, 0 failures, 0 skipped. `SyntheticHrTest` now goes
through `SessionController.open()` on a separate signed-in `Graph`: 11 closed buckets with this session's
id during the 60 s, finish ended the exercise (tracked status 3, no exercise), and wger had 12 rows for
the session, a superset of the buffered `external_id`s; `hr_buffer` empty. A real other-app exercise
(the takeover question) cannot be produced on the emulator; it is a real-watch check (the decision is
unit-tested, the screen compose-tested).

Fix round 2 run (2026-10-26, same stack): 36 tests, 0 failures, 0 skipped; `SyntheticHrTest` buffered 12,
wger 13, exercise ended.

## End-to-end suite (Task 13)

`WatchE2eTest` (`watch/src/androidTest/.../e2e/`) runs against the local wger dev stack (image
`wger-local:2.7.0-device`, emulator mode) on `wear36`, driven by family-assistant
`scripts/watch-e2e/run.sh`. It is not part of `scripts/ci.sh`.

How it runs:
- `run.sh` brings the stack up, publishes coach-shaped weeks with the real publisher
  (`seed_routine.py`): `watchtest` gets a strength day today, `watchtest2` a zone-2 day today with
  `--minutes-override 3`. Then it runs every earlier instrumented class once
  (everything except the `e2e` package).
- It then calls `scripts/emulator-tests.sh` once per method, with `WGER_E2E_METHOD=<method>`. The APKs
  stay installed (`android.injected.androidTest.leaveApksInstalledAfterRun`), so each user's e2e
  database and token store (`e2e-<user>.db`, `e2e-<user>-tokens`) carry over to the next method.
- Instrumentation arguments come from the environment through `watch/build.gradle.kts`, never from a
  command line: `testUser`, `wgerBaseUrl`, `testAccessToken` / `testRefreshToken`, `deviceGrant`.
- Host bridge: the test writes fixed requests into its `files/e2e/req/`. `run.sh` reads them with
  `run-as` and answers in `/data/local/tmp/wger-e2e/ack/`. The requests are `approve` (the app's own
  device flow, approved by `approve_device.py`), `phone_sets` / `phone_end` (`phone_sim.py`, which
  writes Flutter-shaped rows through `/api/v2/upload-powersync-data`) and `republish`. Seed results
  are in `/data/local/tmp/wger-e2e/seed-<user>.json`. Results for the host go in `files/e2e/out/`.
- The assistant halves run on the host after the watch methods:
  - `python -m assistant.wger.sync --once`;
  - `checks.py` (the HR mirror, the talk-test anchor, `run_completion`, the `audit_week` watch
    evidence);
  - `./gradlew :core:defaultStreamProbe --args="--user watchtest --token-file F"`. This is a JVM
    PowerSync client with the default streams only, as a phone has. It prints the device-source rows
    it received.
- JUnit XML and logs go to `build/e2e-reports/<run>/`, which is git-ignored. The run's checklist is in
  `summary.txt` there.

Each brief item, and where it is covered:

| Brief item | Covered by |
|---|---|
| signInDeviceGrantOrTestToken | `watchtest`: the app's device flow (`deviceGrant=true`). `watchtest2`: a host grant. In both, a sync follows and home shows today's seeded label |
| strengthSessionLogsAllSetsWithTargets | 9 planned sets logged on the watch, in its own session: the cap test's ended, empty session is never joined. wger then has 9 tagged logs with `routine`, `iteration`, `slot_entry`, `exercise`, the units and the reps / weight / RIR targets. The session `day` is the seeded day. A reopen of the finished day is "Done today", read-only |
| workoutHrLandsInWgerAsDeviceMeasurements | device rows in wger with `extra_data.session` = that session, on 5 s buckets, dense. Host side: `training.wger_hr` holds the same count after the sync CLI (`checks.py hr`) |
| aWeightAbovePublishedMaxWeightLogsWithoutWarning (was `capWarningUsesPublishedMaxWeight`) | a weight above wger's served `max_weight` for the slot entry is logged at once with no warning and moves to Rest |
| switchToPhoneAndBack | 2 sets on the watch, 2 phone sets: the watch is on set 5 within 30 s. The watch then logs the remaining 5 sets and finishes. Only after that does the phone end the session (Flutter's end-of-workout form; ruling T13-session: an ended session is never logged into again). Then `reusableSession` is null and a reopen is "Done today", read-only. wger has one session for the routine, with 7 tagged and 2 untagged logs. Host: `audit_week`'s watch evidence for it is (watch, switched) |
| zone2DayTimedWithSyntheticHr | Timed (3 min planned). One minutes log of 3 with unit 4, on the seeded day, plus device HR. Host: `run_completion` closes the day by that wger session |
| deviceHrNotOnDefaultStream | `:core:defaultStreamProbe` prints `device_rows=0` with other measurement rows > 0 |
| recordHrForTalkTest | a 2-minute recording gives >= 110 `talk_test` device rows with no session. Host: a `calibration_attempts` row (awaiting_hr, stage inside the recording), then the sync CLI and `finish_calibrations`, gives an anchor |
| startCheckStopBlocksUntilMidnight | removed in W1 (no start check, no stop session, no block); `GymStoreTest.anOldStopSessionIsNeverJoinedAndNeverBlocks` and `SchemaTest.anOldInstallUpgradesAndStartsASession` cover old data |
| staleCacheShowsMayHaveChanged | airplane mode, a refresh fails, the cached plan read with the clock + 61 min is stale, and home shows "may have changed". It runs while today is still open, because a finished day shows "Done" |
| republishMidWeekSwitchesRoutine | a new revision from today makes the watch's current routine the new one after a sync, with today not done |
| hrSinkRefusedOnStockServer | stock `wger/server:2.7.0` and a republish, then a session with 2 sets: its HR rows are parked (`status = refused`), `hr_refused > 0`, the home footer reads "HR not accepted by server", both logs are uploaded and the CRUD queue drains (F15) |
| watchDbSize | the streams fallback was not needed (Task 7), so this is only a cheap guard: the e2e database is <= 50 MB |

Run 2026-10-26 (`build/e2e-reports/20261026-155710/`, stack `wger-local:2.7.0-device`, then stock for the
last method). Every check passed:

- earlier instrumented classes: 57 tests, 0 failures, 0 skipped;
- `WatchE2eTest`: 14 method runs (13 methods; the sign-in once per user), all passed.
  - strength: 9 logs, 13 device HR rows over 60 s, and the same 13 rows in `training.wger_hr`;
  - switch: the watch followed the phone's 2 sets 4.0 s after the request (phone_sim's uploads
    included). The session has 9 logs, 7 of them tagged;
  - talk test: 119 rows, then the anchor (105 bpm);
  - zone 2: 1 log of 3 min with 39 HR rows, closed by `run_completion`;
  - stop: `watch_stops=1`, blocked today and not tomorrow;
  - probe: `device_rows=0`, `other_measurement_rows=5`. With the `source <> 'device'` clause removed
    for the Flutter check, the same probe saw `device_rows=1121`, so it is not vacuous;
  - stock: 5 HR rows parked (`hr_refused=5`), 2 logs uploaded;
  - watch database: 0.4 MB.
- Gate after the fixes: `:core` 191 tests, `:watch` unit 55 tests.

Fix round 1 run (2026-10-26, `build/e2e-reports/20261026-165401/`), after ruling T13-session (no ended
session is joined) and the review fixes. Every check passed again:
- 57 earlier instrumented tests;
- all 14 `WatchE2eTest` method runs, including the reworked strength, switch and read-only reopens;
- all 9 host checks.
- Gate: `:core` 194, `:watch` unit 55.

Review fixes:
- `GymStore`: a stop session needs the watch tag and the marker, and the local `date` is preferred for
  rows this watch wrote.
- `SyncWorker`: logs when no checkpoint arrives within its budget. `requestCheckpoint()` needs
  `CheckpointMode.Requests` in 1.15.2, so it is not used.
- `WatchE2eTest`: refuses a non-local server.
- `DefaultStreamProbe`: prints usage on bad arguments.
- `emulator-tests.sh`: refuses a non-emulator target for the e2e suite.

Found by the suite and fixed, each with a JVM test:
1. `SyncWorker` waited only for `waitForFirstSync()`. After the database's first sync, every run read
   the routines and disconnected before the new connection had delivered anything, so a republished
   routine never reached the watch. The fix is `awaitCheckpointAfter`, tested by
   `PhoneSimulatorTest.aLaterSyncRunWaitsForTheCheckpointOfItsOwnConnection`, which fails with the old
   wait.
2. `GymStore.stopRecorded` and `queueStopSession` matched the local-only `date` column. wger 2.7
   sessions have no `date`, so a stop session synced down from the server never counted. After a
   reinstall, a sign-in or on a second watch, the same-day block was lost and a second stop session
   was queued. They now match the start's local date, tested by
   `GymStoreTest.aStopSessionSyncedDownWithoutDateStillCountsForItsLocalDay`.

Manual Flutter pass (official wger Flutter 2.1.1 `app-release.apk`, sha256 = the release digest, on
`phone36`):
- The phone logged into `http://10.0.2.2:8000`. With the watch's session open (started on the watch,
  1 set logged), gym mode on the phone logged its set into the same session, and the watch then showed
  set 3 of 3.
- After a phone set into a session the watch had already finished, Flutter 2.1.1 created a second
  session. Its log-time rule (`workout_logs_repository._sessionIdFor`: a covering session, else an open
  one within 5 h, else a timeless same-day one) does not reuse an ended session. The watch's
  `GymStore.pick` then mirrored the end-of-workout form (`session_page.dart`), which does.
- Fix round 1, controller ruling T13-session: `GymStore.reusableSession` / `startOrJoin` now follow
  `_sessionIdFor`. An ended session is never logged into again; a finished day reopens read-only
  (`GymStore.finishedToday`). An ended day that is not complete gets a new session, as Flutter does.
  The two clients therefore never log the same day into different sessions.
- With device rows on the phone's default stream, the app did not crash: the dashboard, Body and
  Heart rate pages all rendered.

Already covered by earlier classes, and not repeated here:
- the takeover question: a real-watch check, see Task 9;
- the HR drain on Stop and Finish: `HrDrainTest`;
- the tile's start: `TileStartTest`;
- the 60 s synthetic session and talk test: `SyntheticHrTest`, `SyntheticTalkTestTest`.

## Production heart-rate gate check (2026-10-26)

```
$ ./gradlew :watch:assembleDebug -Pwger.baseUrl=https://example.org
A problem occurred configuring project ':watch'.
> wger.baseUrl example.org is not local: pass -Pwger.deviceSourceConfirmed=true only after the device source is released and deployed
BUILD FAILED

$ ./gradlew :watch:assembleDebug -Pwger.baseUrl=https://example.org -Pwger.deviceSourceConfirmed=true
BUILD SUCCESSFUL      (BuildConfig: WGER_BASE_URL="https://example.org", HR_SINK_ALLOWED=true)

$ ./gradlew :watch:assembleDebug        # defaults rebuilt afterwards
BUILD SUCCESSFUL      (BuildConfig: WGER_BASE_URL="http://10.0.2.2:8000", HR_SINK_ALLOWED=true)
```

## Release-variant checks (fix round 1, 2026-10-26)

The 10.0.2.2 default applies to debug only. The release `WGER_BASE_URL` is a lazy provider, so debug and
test tasks configure without `-Pwger.baseUrl`.

| Command | Result |
|---|---|
| `:watch:assembleDebug` | BUILD SUCCESSFUL |
| `:watch:assembleRelease` | BUILD FAILED: "release builds require -Pwger.baseUrl=<https url of the wger server>; the 10.0.2.2 default is debug only" |
| `:watch:assembleRelease -Pwger.baseUrl=https://example.org` | BUILD FAILED: HrGate message (wger.baseUrl example.org is not local ...) |
| `:watch:assembleRelease -Pwger.baseUrl=https://example.org -Pwger.deviceSourceConfirmed=true` | BUILD SUCCESSFUL (`watch-release-unsigned.apk`) |

## Release-variant checks (final fix wave, 2026-10-26)

| Command | Result |
|---|---|
| `:watch:assembleRelease -Pwger.baseUrl=http://localhost:8000` (+ signing) | BUILD FAILED: "release builds require an https:// wger.baseUrl, got 'http://localhost:8000'" (W-11) |
| `:watch:assembleRelease -Pwger.baseUrl=https://example.org -Pwger.deviceSourceConfirmed=true` (no signing) | BUILD FAILED at `checkReleaseSigning`: "release builds must be signed: set -Pwger.signing.storeFile (or WGER_SIGNING_STORE_FILE), ... see docs/release.md" (W-15) |
| the same with a throwaway key (`-Pwger.signing.*`, key outside the repo) | BUILD SUCCESSFUL, `watch-release.apk` signed (apksigner: V2, CN=wger-wear throwaway) |
| `:watch:assembleReleaseLocal` (+ the throwaway key) | BUILD SUCCESSFUL, `watch-releaseLocal.apk` 8.7 MB, R8 + resource shrinking, signed |

## Minified release (W-16)

`releaseLocal` (the release build type's R8, `proguard-android-optimize.txt` + `watch/proguard-rules.pro`,
resource shrinking and signing, pointed at `http://10.0.2.2:8000`) signed with a throwaway key kept
outside the repository, installed on wear36 (debug build uninstalled first), against the local dev stack
(`WGER_SITE_URL=http://10.0.2.2:8000 up.sh`), driven over adb/uiautomator:

1. launch, Sign in -> "Use a code instead", the code approved on the host (`approve_device.py`): signed in;
   the first `SyncWorker` run brought the coach-published routine (`seed_routine.py`, strength, today);
2. Start -> set 1 of 3 -> Log -> rest (20 s of synthetic heart rate) -> Finish (two taps) -> "Session saved";
3. wger: the new session (day 247, ended, no notes), 1 log with the watch tag, 8 `source=device` rows
   whose `extra_data` names the session;
4. "Record heart rate (talk test)" -> 15 s -> Stop -> "Symptoms — stop training today" -> stop screen;
   wger: the stop session (`[coach-watch stop=symptoms]`, no routine) uploaded through PowerSync, talk-test
   device rows present (this is the 0.1.1 run; W1 later removed the Symptoms button and the stop session,
   and Stop now ends on the `talk_safety` text with Close only);
5. the tile (debug surface add-tile) rendered "Strength A / Squats";
6. logcat: no crash, no `ClassNotFoundException` / `NoSuchMethodError`.

No keep rule was needed. The instrumented suite itself runs on the debug build (its test APK is not
built against the minified app).

## Version pinning

Checked on **2026-10-26**. Rule: the newest stable release (no alpha/beta/rc) whose artifact was
published at least 14 days earlier (on or before 2026-10-12). Publication date is the `Last-Modified`
of the `.pom` on the repository. Sources: `https://dl.google.com/android/maven2/` (Google Maven, for
`androidx.*`) and `https://repo.maven.apache.org/maven2/` (Maven Central, Tink and Robolectric); the
version lists come from each artifact's `maven-metadata.xml`.

| Library | Pinned | Published | Newer but skipped |
|---|---|---|---|
| `androidx.wear.compose:compose-material3` / `compose-foundation` | 1.7.1 | 2026-10-07 | none |
| `androidx.wear.tiles:tiles` | 1.6.2 | 2026-07-29 | none |
| `androidx.wear.protolayout:protolayout` | 1.4.2 | 2026-07-29 | none |
| `androidx.work:work-runtime-ktx` | 2.12.0 | 2026-09-23 | none |
| `com.google.crypto.tink:tink-android` | 1.23.0 | 2026-07-09 | 1.24.0 (2026-10-16, under 14 days) |
| `org.robolectric:robolectric` | 4.17 | 2026-09-10 | none |
| `androidx.datastore:datastore` (Task 8) | 1.2.1 | 2026-03-11 | 1.3.0 (2026-10-21, under 14 days) |
| `androidx.activity:activity-compose` (Task 8) | 1.13.0 | 2026-03-11 | none |
| `androidx.test:runner` (Task 8) | 1.7.0 | 2025-07-30 | none |
| `androidx.test:core` | 1.7.0 | 2025-07-30 | none |
| `androidx.test.ext:junit` | 1.3.0 | 2025-07-30 | none |
| `androidx.compose.ui:ui-test-junit4` / `ui-test-manifest` | 1.12.1 | 2026-09-09 | none |
| `androidx.wear:wear-ongoing` (Task 9) | 1.1.0 | 2025-09-10 | none |
| `androidx.wear.tiles:tiles-testing` / `tiles-renderer` (Task 10, test-only, `tiles` version) | 1.6.2 | 2026-07-29 | none |

Fixed by the plan (spike values): Kotlin 2.3.20, AGP 9.2.1, Gradle 9.6.1 (wrapper pinned with
`distributionSha256Sum` 9c0f7fae...9e14, verified against gradle.org's published checksum),
`com.powersync:core` 1.15.2, Ktor 3.5.2, kotlinx-coroutines 1.11.0, kotlinx-serialization-json 1.11.0,
`androidx.health:health-services-client` 1.1.0, `androidx.wear:wear-phone-interactions` 1.1.1,
JUnit 4.13.2. compileSdk 37 (`compileSdk { version = release(37) }`), targetSdk 36, minSdk 30, JDK 21.
Only the libraries `:core` and `:watch` use today are wired into modules; the rest are catalog pins
for later tasks.

W1 (0.1.2): `StartCheckTest`, `startCheckStopBlocksUntilMidnight` and the symptom tests were removed with
the behaviour they covered.

## Screenshots

`scripts/screenshots.sh` regenerates `docs/screenshots/*.png` on `wear36` from the instrumented classes in the
`screenshots` package (`ScreenScreenshotsTest`: fixture screens; `LiveScreenshotsTest`: home, tile and the
idle-prompt notification from the running app with a fake sign-in and the `TestPlans` day). They need no
wger server, so they also run in the plain emulator suite; see `docs/screenshots/README.md`. Run
2026-11-13: 21 tests, 0 failures, 24 PNGs.

## Session screens (0.2.0)

The session is tested in layers, none of which needs a server:
- `:core` `WorkoutTest` (`core/.../session/`): every rule of the workout model as a pure function (start,
  log, skip, add set, adjusting, the forward rule after a rest, finishing, empty and one-entry days, more logs
  than planned sets); `StepEngineTest` covers `matchedSlots`; `SessionViewModelTest` drives the model through
  the view model against a real in-memory PowerSync and `GymStore` (rows written are those of 0.1.2).
- `:watch` unit tests: `SessionTextTest` (every string of the new faces and the dot model), `RoundBandTest`.
- `:watch` instrumented (`wear36`, `session/`): `ExercisePageTest` (set face, adjusters and crown, finished
  face, All-done page), `RestFaceTest`, `WorkoutScreenTest` (the pager: swiping, actions naming their page,
  a tap on a page that is not the current one only selects it, a rest end following the page swiped to),
  `BackGestureTest` (back is a right swipe on the first page or from the left edge on any page, by a pointer
  handler: the library `SwipeToDismissBox` broke the pager's swipes on the emulator; the session keeps running
  and reopening follows spec section 5.2), `ScrollResetTest`, `SessionScreensTest`, and `clipping/` (below).
- Back and reopening after review: a middle swipe is back only while the pager rests on page 0
  (`WorkoutScreenTest` swipes right while the watch's own move leaves page 0, clock paused: no back; a right
  swipe on a resting page 0 is back exactly once, a mostly vertical diagonal and a swipe left are not; Compose
  input, so this is the handler's back and not the window's). `BackGestureTest` sends real `input swipe` on
  page 0 (vertical, mostly vertical diagonal, left: the activity stays resumed, the swipe left shows page 1),
  and returns to the same activity after `KEYCODE_HOME` (`onRestart`): from the finished page it shows All
  done, a set face stays as it was. A drag-less page change (the pager's `PageRight` semantics action, as
  TalkBack) is reported once and kept (`WorkoutScreenTest`).
- Log and Skip are 48 dp high; on a 192 dp screen at font scale 1.24 they are 37 dp (a known limit: on API 34+
  the shortfall comes from the four small text lines above them), and the tests assert that floor.

Run 2026-11-17 (`wear36`, version 0.2.0): `scripts/emulator-tests.sh` without the local stack: 392 tests, 0
failures, 13 skipped (the synthetic-stack and `WatchE2eTest` tests, which need the local stack). End-to-end run 2026-11-17 (`build/e2e-reports/20261117-172018/`, local stack `wger-local:2.7.0-device` on fresh volumes, then stock): earlier instrumented classes 377 passed; `WatchE2eTest` passed `signInDeviceGrantOrTestToken` (both users), `staleCacheShowsMayHaveChanged`, `strengthSessionLogsAllSetsWithTargets` (9 logs), `workoutHrLandsInWgerAsDeviceMeasurements`, `republishMidWeekSwitchesRoutine`, `switchToPhoneAndBack`, `recordHrForTalkTest`, `watchDbSize`, `zone2DayTimedWithSyntheticHr` and `hrSinkRefusedOnStockServer`; the host checks passed except as below. Four results failed, none from 0.2.0: the family-assistant runner still names `capWarningUsesPublishedMaxWeight` and `startCheckStopBlocksUntilMidnight`, which 0.1.2 removed (0 tests ran), so `watch-stop-seen-by-sync` has no stop to see; and `default-stream-probe` needs non-device measurement rows that the fresh volumes did not have (it found 0 device rows, the property it guards). The runner does not yet run `aWeightAbovePublishedMaxWeightLogsWithoutWarning` (added in 0.1.2); updating its method list is a family-assistant follow-up. The earlier stack failure was stale volumes against a regenerated `.env` (fixed by `docker compose down -v`), then `uv` missing from a non-interactive shell's PATH (run with `~/.local/bin` on PATH).

Back and reopening fix round (2026-11-17, `wear36`): `scripts/ci.sh` passes with `:core` 260 tests and `:watch`
unit 80 tests (0 failures). `WorkoutScreenTest` 20 and `BackGestureTest` 12 pass; the full
`scripts/emulator-tests.sh` without the local stack: 388 tests, 0 failures, 13 skipped (the same skipped tests).

## Clipping (session screens, Task 2)

Spec §4.6: no text is cut by the round edge when a screen first appears. `ClippingTest`
(`watch/src/androidTest/.../clipping/`) shows every clip-checked fixture of `FIXTURES`
(`screenshots/Fixtures.kt`, the same catalog `ScreenScreenshotsTest` photographs) inside `DeviceFrame` on a
192 dp round screen and at the emulator's own size (227 dp on `wear36`), at font scale 1.0 and 1.24, and
asserts `clippedLines` is empty. `clippedLines` takes every drawn line's box from its `TextLayoutResult`
(cut to the part its ancestors' clips let through) and reports it when a corner lies outside the frame's
circle. Lines outside scrolling content (the rest face, the talk test's Stop layout) are always checked.
Lines inside vertically scrolling content (their nearest ancestor with a vertical scroll axis range) are
checked except in the bottom strip where content scrolls in under the round edge, and only when that
content can still scroll them out of it. The strip is one height per frame: below the bottom of
`roundBand` for the lists' text inset (`roundTextSide()`: the scaffold's side padding plus
`ListTextInset`, the band `RoundList` uses), whatever a line's own width (a wide line does not get a
larger strip). "Can scroll it out": for a plain scroll (pixels) the remaining scroll is at least the
line's depth into the strip; for a lazy list (its range is an estimate, not pixels) any remaining
scroll. A cut line in the strip of content that fits the screen, or that is scrolled to its end, is
reported. The
curved time has no text layout. `ClippingCheckerTest` proves the checker (among others: a cut line low in
scrolling content is not reported, the same line outside scrolling content is, a cut line high in scrolling
content is, a near-full-width cut line at 62 % of the height is, a low cut line whose content cannot scroll
it out of the strip is) and the frame (forced size, `LocalConfiguration` and `LocalWindowInfo` at 192 dp, round, font
scale). The largest font scale, 1.24, was read on `wear36`
(Settings, Display size & text, Font size at "Largest": `settings get system font_scale` = 1.24; the steps
are 1.0, 1.06, 1.12, 1.18, 1.24). The 0.1.2 set screen no longer exists; the exercise pages and the rest face are checked like every other screen.
The session's `Idle` and home's `Loading` show only a spinner (no text) and have no fixture. Run:

    scripts/emulator-tests.sh -Pandroid.testInstrumentationRunnerArguments.package=io.github.barkerd427.wgerwear.clipping

Before the fix: 80 of 136 cases failed, at both sizes and both scales (`take-over native x1.0` among them).

**Cause.** Every list screen (`SessionList`, home, sign-in) handed `ScreenScaffold`'s default content
padding straight to its `TransformingLazyColumn`: 10 % of the screen height above the first item (23 dp
on 227 dp, 20 dp on 192 dp) and 5.2 % at the sides, and no item asked for more with
`minimumVerticalContentPadding`, so the list put its first row's top at 10 %. Rows are full-width
rectangles at every height, but a round screen is only as wide as its chord there: 23 dp below the top
of the 227 dp circle the chord is 137 dp, while a centered text row is 203 dp wide and a button's label
starts 26 dp from the side (12 dp list padding + 14 dp button padding). The test's reports show it:
`take-over native x1.0` gave "Another app is recording" at [37, 46, 417, 83] px (density 2): its top is
46 px = 23 dp, exactly the scaffold padding, where the circle only spans x 90 to 364 px. The same mismatch
cut lines at the bottom: the list ran rows down to the screen's bottom edge, so whatever row sat there on
first appearance had a wholly visible line in the circle's lower corners (`home-today native x1.0`: "test)"
of the second button at [52, 360, 118, 396] px, outside the circle left of x 75 px at that height; visible
in the 0.1.2 `home-today.png`). Material 3's own edge treatment (`TransformationSpec`) scales rows down
near the edges, which shrinks the text, and the app does not use it. In general a line kept `L` from both
sides is inside a circle of radius `R` only within `√(R² − (R − L)²)` of the middle, so no top padding
alone can keep a list that scrolls under the bottom edge from cutting a line just above that edge.

**Fix** (`session/SessionUi.kt` `RoundList`, used by every list screen): text stays a button label's
inset from the list's sides (`ListTextInset`, `ButtonDefaults.ButtonHorizontalPadding` = 14 dp, added to
`Centered`, home's footer and the talk-test note; button labels already had it), the list starts at the
top of the band where such a line fits the circle (`roundBand`: 42 dp on 227 dp, 33 dp on 192 dp, instead
of 23 / 20 dp). Like every Wear OS list it fills the screen and scrolls under the round bottom edge, with
the scaffold's bottom padding so the last item can scroll clear of it. (A first version ended the list's
viewport at the band's bottom, a flat cut-off with a dead strip under it; it was rejected on sight, and
the spec's test rule now leaves that bottom strip of scrolling content unchecked instead.) The talk-test
screen (`StopLayout`, not a list) had the same cause at 192 dp and 1.24: its text, bottom-aligned in a fixed
top half, outgrew the half and ran up into the narrow top of the circle; it now does not start above the
band's top and pushes the Stop down instead, but never below Stop's minimum height (`STOP_MIN_HEIGHT`,
the 52 dp button height, which `ClippingTest` asserts on the three Stop layouts in all four
configurations): Stop's height is reserved first. No type size and no copy changed.

What it costs: the first row starts lower (42 dp instead of 23 dp on 227 dp), so a row that used to show
in full can now sit in the bottom strip, scrolling in under the edge. Fixture steps that tap a button below
the fold scroll to it and tap; they do not scroll back, so each fixture shows the state as the user sees it
after the tap. For that to be what the user sees, a screen whose states share one list (sign-in, home)
starts each new state from its top: `RoundList(resetKey = ...)` keys the list state on the state's class
(`ScrollResetTest`). A fixture whose `mustShow` text does not prove its own state, or whose proof is below
the fold somewhere, names the proof in `proves`; the tests scroll to it after the clipping check and the
screenshot. A `RoundBandTest` (JVM) pins the band for both sizes.

Run 2026-11-17 (`wear36`, after the lists went back under the round bottom edge): `ClippingCheckerTest` 10,
`ClippingTest` 136, `ScreenScreenshotsTest` 35 (one per fixture), `ScrollResetTest` 2, all passed; the whole
emulator suite 265 tests, 0 failures, 13 skipped (the e2e and synthetic-stack tests without the local stack).
`scripts/ci.sh` passes; `:watch` unit tests include `RoundBandTest` 3.

## 0.2.1 background-network findings (2026-11-24)

A device probe on the owner's watch settled why background uploads failed. This section records what it showed
and what it did not.

**Setup.** The watch was on the wrist and not charging. A separate, throwaway probe package (since uninstalled)
sent HEAD requests to the configured server's base URL, with no token. The probe logs are not committed.
Both the Wi-Fi network and the companion Bluetooth proxy network were `NOT_METERED`. Data Saver was on
(`rbStatus=3`) but applies only to metered networks, so it is irrelevant here.

**Probes.** REG is a regular `CONNECTED` one-shot. EXP is an expedited one. RETRY is an expedited one that
returns `Result.retry()`. TRAMP is a regular job, delayed 60 s, that enqueues an expedited one after
`am kill`. FGS is a foreground-service start from the background. Run 1 left the screen free to turn off with
the app in the background. Run 2 held the screen on (`svc power stayon true`, which works only while plugged
in) with the app in the background, and ran REG, EXP and FGS only. Times are measured from each probe's trigger.

| Probe | Run 1 (screen off) | Run 2 (screen held on) |
| --- | --- | --- |
| REG | did not start for 291 s; `blocked=false`, HTTP 204 (2xx) | started after 0.38 s; `blocked=false`, HTTP 204 (2xx) |
| EXP | did not start for 242 s; `blocked=false`, HTTP 204 (2xx) | started after 0.25 s; `blocked=false`, HTTP 204 (2xx) |
| RETRY | did not start for 193 s; `blocked=false`, HTTP 204 (2xx); the retry ran about 40 s after the first attempt, also 204 | not run |
| TRAMP | the delayed job did not start for 141 s; its expedited follow-up started 0.5 s later; `blocked=false`, HTTP 204 (2xx) | not run |
| FGS | refused at once with `ForegroundServiceStartNotAllowedException`; no network was tested | refused at once with the same exception; no network was tested |

In run 1 the REG, EXP and RETRY jobs all started within 0.1 s of the probe's activity coming to the top. The
TRAMP chain followed within 1.2 s. Every request that ran had network (`blocked=false`, HTTP 204).

**Doze state.** Run 1: one live `adb shell dumpsys deviceidle` read during the wait (not in the log) showed
`mState=IDLE`, `mScreenOn=false`, `mCharging=false`. Run 2: the reads at the top of the log show `mScreenOn=true`,
`mState=ACTIVE`, then `mState=INACTIVE`. The state was never `IDLE`.

**Conclusions.**

- The block is Doze, which the device enters quickly once the screen is off. It is not a per-app Wear
  restriction and it is not Data Saver.
- With the screen on, ordinary jobs start at once and get network. In Doze, expedited jobs do not help (EXP and
  RETRY waited as long as REG), so the app needs no trampoline, no quota handling, no user-initiated job and no
  Data Saver handling.
- A foreground service cannot be started from the background (FGS, both runs). The post-Finish hold must
  therefore continue the session's running service and never start a new one.
- A tile-started worker that stopped on "Constraints not met" fits this: the screen turned off under it.

**AOSP citation** (frameworks/base `android16-qpr2-release` @45034f0663f9, read 2026-11-24). A foreground service
keeps network in Doze:

- `NetworkPolicyManager.java:187-188`: `FOREGROUND_THRESHOLD_STATE = PROCESS_STATE_BOUND_FOREGROUND_SERVICE`.
  `:831-838`: `isProcStateAllowedWhileIdleOrPowerSaveMode` is
  `procState <= FOREGROUND_THRESHOLD_STATE || (capability & PROCESS_CAPABILITY_POWER_RESTRICTED_NETWORK) != 0`.
  `PROCESS_STATE_FOREGROUND_SERVICE` qualifies. `PROCESS_STATE_TOP_SLEEPING` does not.
- `NetworkPolicyManagerService.java:4701-4703` applies `FIREWALL_CHAIN_DOZABLE` while `mDeviceIdleMode`.
  `:4850-4858` allows a uid that is allowlisted or `isUidForegroundOnRestrictPowerUL` (`:4366-4370`). The
  chain-enable path (`:4724-4725`) and a procstate change (`:4436-4442`) re-apply it. The `APP_BACKGROUND` rule
  also allows a foreground service.

**Not yet shown on the device:** network for a running foreground service with the screen off. Task 10
Scenario B checks it.

## 0.2.1 device verification

Device checks for 0.2.1 (versionCode 5) on the owner's watch. The section records pass/fail only.

**Setup.**

- Signed 0.2.1 (versionCode 5) installed over 0.2.0 on the owner's watch, keeping its queue.
- The Data Saver allowlist entry left from the 11-23 recovery was removed. It now reads 0.
- The default network was unmetered.

**Network cut.** `cmd connectivity set-package-networking-enabled false <package>` alone did NOT block. Its deny
bit has no effect while FIREWALL_CHAIN_OEM_DENY_3 is disabled, which is the default. The working cut is
`cmd connectivity set-chain3-enabled true` plus the deny bit. Restore is the allow bit plus
`set-chain3-enabled false`. The `blocked=true` read in `dumpsys connectivity` never matched, so the cut was
verified by server counts instead.

**Results.**

| Scenario | Result | Notes |
| --- | --- | --- |
| A. Natural deep Doze | Not run | The owner declined 15 minutes of stillness. Informational only. |
| D. Heart-rate freshness | Pass | Off the wrist, "♥ not on wrist" or "♥ <n> · old" appeared within about 15 s. A plain "♥ <n>" showed once back on (owner report). |
| B. Hold delivers the workout in deep Doze | Pass | Workout with the network cut for its whole length, `force-idle` used. Details below. |
| C. End screen keeps syncing | Not run | Owner did a full workout instead of short test sessions. Covered by instrumented tests only. |
| E. Notice when left | Not run | Same reason as C. Covered by instrumented tests only. |

**Scenario B detail.**

- With the screen off, deep Doze was on, the service was foreground, and the `wger-wear:hold` lock was live.
- With the network cut and no adb, the server's log count stayed at the one set that went up before the cut. This
  confirms the cut. The hold kept polling without gaps.
- After the network was restored and still with no adb, the CRUD rows arrived and the heart-rate rows followed
  by the hold's end.
- The hold ended DRAINED, so every heart-rate row went up.
- Every read up to the end of the hold showed deep Doze, screen off, service running and lock live. Shortly after
  the end, the service and the lock both read 0.
- Wake-lock read check: 1 while held, 0 after release.
- The watch showed "Everything uploaded ✓".

**Test data.** None deleted.

**Cleanup.**

- Network allow bit: restored.
- Chain 3: disabled.
- `mForceIdle`: 0.
- Screen timeout: not changed.

## 0.2.2 gate

`scripts/ci.sh` passes at the 0.2.2 release commit: `build-logic` 7 tests, `:core` 412, `:watch` unit 172 (0
failures, 0 skipped), `:watch:lintDebug` and `:watch:assembleDebug` pass.

The full instrumented suite (`scripts/emulator-tests.sh`, `ANDROID_SERIAL=emulator-5554`, never the real watch) ran
on `wear36`: 572 tests, 0 failures, 13 skipped (the synthetic-stack and `WatchE2eTest` tests, which need the local
stack; the same 13 as 0.2.1).

**A local wger stack must be DOWN for instrumented runs and screenshots.** The emulator reaches it at
10.0.2.2:8000, and with it up `SyncRunTest.aRunDuringASessionUsesTheSessionsConnection` and
`LiveScreenshotsTest.homeTileAndNotification` fail (both pass with it down).

**`ClippingTest` and scrolled pages.** A fixture with `opensScrolled = true` (an exercise page or rest face with
logged sets, which opens on its face below the done sets on purpose) is clip-checked as it appears, at the opening
position (`clippedLines`, then `assertShown`); only then must scrolling back move it (`before != after`), the reverse
of the at-start check. A fixture with `atStart = true` (a list scrolled to its top, such as `done-sets`) gets its own
at-rest check: scrolling back must not move it. `cases()` takes fixtures with `firstAppearance`, `atEnd` or
`atStart`.

**The tile screenshot.** `LiveScreenshotsTest` saves `tile-today.png` only after the accessibility tree shows both
the seeded day's title and "Start" visible inside the 454 x 454 display (polled up to 10 s, one retry after going
home); otherwise it fails with "tile not on screen", so the watch face can never be saved as the tile.


## 0.2.3 gate

0.2.3 adds editing a logged kg set on the watch (f32570e, tests in 8ed9f02). It supersedes 0.2.2, which was signed
and sideloaded on the owner's watch but never published; the owner's device checks for 0.2.2 carry to 0.2.3.

`scripts/ci.sh` passes at the 0.2.3 release commit: `build-logic` 7 tests, `:core` 418, `:watch` unit 172 (0 failures),
`:watch:lintDebug` and `:watch:assembleDebug` pass.

The full instrumented suite (`scripts/emulator-tests.sh`, `ANDROID_SERIAL=emulator-5554`, never the real watch) ran
on `wear36`: 565 tests, 0 failures, 13 skipped.
