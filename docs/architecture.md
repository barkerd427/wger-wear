# Architecture

```
wger server  <-- PowerSync (manager_routine / manager_workoutsession / manager_workoutlog) -->  :watch
                  REST (powersync-token, upload-powersync-data, date-sequence-gym)
```

- `:core` (Kotlin JVM, toolchain 21), no Android dependencies, tested on the JVM with real in-memory
  PowerSync databases and Ktor `MockEngine` servers:
  - `model/`: routine model, today resolver, exercise kinds (`Kinds.kt`) (Task 6).
  - `sync/Schema.kt`: `wgerWatchSchema` (synced `manager_routine`, `manager_workoutsession`,
    `manager_workoutlog`; local-only `routine_cache`, `exercise_names`, `kv`, `hr_buffer`, `upload_rejected`) and `kv`
    helpers.
  - `sync/WgerConnector.kt`: credentials from `/api/v2/powersync-token`, one request per op to
    `/api/v2/upload-powersync-data`; a 2xx `{error}`, and a 404 with wger's JSON `detail` to a
    `manager_workoutlog` PATCH, refuses an op (parked, see Queues); every other failure, any other 404
    included, leaves it queued; `connectWatch`.
  - `sync/AccessTokens.kt`: the token interface and `TokenGate`, the 401 rule shared by every queue
    (one refresh and retry; a second 401 calls `needsSignIn()` and pauses that queue until a new
    token exists).
  - `sync/GymStore.kt`: Flutter-compatible session reuse (Flutter 2.1.1's log-time rule
    `_sessionIdFor`, ruling T13-session: an open session started at most 5 h ago, else an open one
    without a start dated today; an ENDED session is never logged into again), sessions, tagged logs,
    end times that never move backwards, `sessionLogs`.
  - `sync/StepEngine.kt`: the current set from the session's logs.
  - `sync/RoutineCache.kt`: date-sequence-gym and exercise names over REST, cached locally.
  - `hr/`: `HrContract`, `downsample`/`BucketBuffer`, and `HrSink`, the heart-rate queue
    (`hr_buffer`) uploaded to wger outside the PowerSync CRUD queue. See `docs/hr-adapter-contract.md`.
  - `auth/Oidc.kt`: allauth.idp.oidc client (PKCE S256, code exchange, refresh, device grant, revoke).
    Form posts carry `Content-Type: application/x-www-form-urlencoded` without a charset: oauthlib
    answers `invalid_request` otherwise (seen on the local stack).
  - `auth/TokenManager.kt`: the app's `AccessTokens`. Single-flight refresh under a `Mutex`
    (`forceRefresh(rejected)` skips the refresh when another queue already replaced the token); the
    rotated pair is stored before the new access token is handed out; `invalid_grant`, any other OAuth
    refusal, or a queue's second 401 -> `NeedsSignIn`, persisted, after which `get()` throws
    `NeedsSignInException` without any request until the user signs in again. Network errors, 5xx, 408,
    429 and 4xx answers without an OAuth `error` code (proxy pages) are transient and keep
    `SignedIn`. A pause write queued by `needsSignIn()` is dropped if a sign-in or sign-out happened
    first; a failed token save after an account-switch clear leaves the app signed out. The device
    grant retries transient poll failures until the code expires. allauth rotates refresh tokens on every refresh; the old one
    then answers `invalid_grant` (checked on the local stack, 2026-10-26).
  - Account switch (security review, Task 8): `Tokens.subject` is the account's `sub` from
    `/identity/o/api/userinfo` (the device grant answer has no id_token on wger 2.7), resolved and
    persisted with the tokens at every sign-in and carried across refreshes. `TokenManager.signIn`
    calls its `onAccountChange` (the app passes `clearAccountData`: `disconnectAndClear(clearLocal =
    false)` plus emptying `hr_buffer`, `routine_cache`, `exercise_names`, `kv`) when the stored subject
    differs or is unknown (including after sign-out or a store that predates subjects), under the token
    lock and before the new tokens are stored, so the previous account's unsent sessions, logs
    and HR rows can never upload under the new one. Same subject keeps everything. No subject
    from userinfo -> the sign-in fails and nothing changes. The watch's `Graph.syncLock` keeps a
    running `SyncWorker` from interleaving with a switch.
  - `sync/TodayReader.kt`: `TodayView` (today, done, first exercise) from the synced tables and
    `routine_cache`, re-read on table changes.
  - `session/` (Task 9): `SessionViewModel`, the session state machine (Idle, Set, Rest, Timed, AllDone,
    IdlePrompt, DoneToday, Finished, Ended). It lives in `:core` (plain Kotlin, no Android types) so it is
    tested on the JVM against a real in-memory PowerSync database, the real `GymStore` and a real
    `HrSink` (the Android PowerSync driver cannot run under Robolectric). Rules:
    - the current set always comes from the session's logs (`currentStep`), so a phone log advances
      the watch; the crown adjusts the focused field (weight by `weightStep`, reps by 1, RIR 0–5); every set is logged as entered, with no cap or RIR check;
    - rest = the entry's `restS`, else 90 s, labelled as the default (spec §7.10); rest timers and
      timed days use `ElapsedClock`, never the wall clock;
    - a cardio or mobility day with a minutes entry runs `Timed` (the entry comment verbatim as the zone
      text) and logs one log in whole minutes, `repetitions_unit` 4 (nothing under one minute);
    - every planned set done (on either device) shows "All sets done" (Finish / Add set); nothing ends
      by itself; Finish takes two taps everywhere;
    - fix round 1:
      - reopening a finished day (one of today's ended sessions of the routine has nothing left, or
        the timed entry already logged; `GymStore.finishedToday`) shows "Done today" read-only. An
        ended session that did not finish the plan is not rejoined: the next Start opens a new session
        (Flutter does the same for a set logged after an end). no hooks (no exercise, service or connection), no end time moved,
        no second minutes log (conservative choice over "Add another set" on a closed session).
      - idle end on the elapsed clock (fix rounds 1 and 2): strength (and timed without a plan) after
        30 min without interaction; timed 15 min after max(start + planned, last Continue) ->
        "Still training?" with a vibration, a high-priority notification with Continue / Finish
        actions, and a second buzz after 4 min; no answer in 5 min ends the session. Every exit from
        the prompt (timeout, Finish, the watch ending the exercise, a reopen after process
        death) ends at the idle end: the last activity (strength) or max(start + planned, last
        Continue) (timed), with minutes counted only up to there.
      - wake-ups: the view model's `nextDeadlineMs()` (rest end, prompt, second buzz, idle end) is
        armed as an `ELAPSED_REALTIME_WAKEUP` alarm with `setAndAllowWhileIdle` (`SessionAlarms`,
        `SessionReceiver` -> `tick()`), so Doze cannot stall them. No exact alarm: on API 33+
        `SCHEDULE_EXACT_ALARM` is denied by default and `USE_EXACT_ALARM` is for alarm-clock and
        calendar apps under Play policy; the inexact tolerance is fine for minute-scale idle rules. The
        rest end, which needs seconds, also holds a partial wake lock for the rest's length.
      - a timed session joined after a restart keeps its start (`datetime_start`); the zone is read at
        each use (`{ ZoneId.systemDefault() }`); view models release their waits when over or closed.
    - finish: the session end time, then the exercise stops (`SessionHooks.onFinished`), then
      `SessionHr.finish()`: the open 5 s bucket is buffered and `HrSink.record(sessionId, "workout")`
      uploads.
    `SessionHr` passes Health Services samples through `BucketBuffer(5)` and buffers each closed bucket
    with `HrSink.buffer(sessionId, "workout", s)`. `TalkCopy` (`core.record`, built by `talkCopy(res)` from `res/values/talk.xml`) holds the compiled-in talk-test copy.
  - `sync/AccountGate.kt` (binding item from the Task 8 reviews): every session write (session, log,
    `hr_buffer` row) runs in `ifCurrent(epoch)`; `Graph.signedIn` (only when the
    account really changes), `signOut` and `resetSignIn` run their clear in `switching { endSessions ->
    }` under `syncLock` and call `endSessions()` first. A write lands before the clear (and is cleared)
    or is dropped; it never lands after. Running sessions see the new epoch and end (`Ended`: exercise
    and service stopped). The HR upload (`SessionHr.record`) also holds `syncLock`, so rows are never
    sent with the next account's token. Session writes do not take `syncLock`, so logging a set never
    waits for a 60 s sync run.
  - `time/ElapsedClock.kt`: monotonic milliseconds (`SystemClock.elapsedRealtime` on the watch).
    `StorageStatus.sinceElapsedMs` and the home screen's 5-minute reset rule use it (Task 8
    carry-over), so setting the wall clock cannot bring the reset offer forward.
  - `uuid/Uuid7.kt`: UUIDv7 ids minted offline; `uuid7Tagged` marks watch-minted logs
    (and, in older releases, stop sessions, which are now only filtered when read) with `rand_a = 0xA7C`.
- `:watch` (Android application, AGP built-in Kotlin, Compose plugin): the Wear OS app. `Graph` wires
  one `TokenManager` into `WgerConnector`, `HrSink` (`enabled = BuildConfig.HR_SINK_ALLOWED`) and
  `RoutineCache`; `SecureTokenStore` keeps the pair Tink-encrypted (Keystore-wrapped keyset; a
  cleartext fallback is refused) in one DataStore file. `SecureTokenStore.create` never throws and does no Keystore work;
  `KeystoreTokenStore` opens the Keystore on first use, retrying with a 250 ms / 1 s backoff. Only a
  confirmed failure wipes the keyset prefs, token file, master alias and canary alias and rebuilds (signed out; still
  failing -> permanently unavailable). Confirmed means: (a) a separate canary key passes an
  encrypt/decrypt round trip, the master alias reads as missing, still reads as missing after a
  second canary round trip, and did so in an earlier diagnosis of the same boot 60 s to 30 min before
  (first sighting kept in plain prefs as `Settings.Global.BOOT_COUNT` + `elapsedRealtime`, never the
  wall clock; another boot, an older or "future" sighting is replaced, an unreadable boot count never
  confirms) while a keyset or token file exists; or (b) the master key passes a round trip, the
  stored keyset fails with a real tag or parse error (BadPaddingException, Tink's "Parse keyset
  failed" / "invalid keyset", non-hex), and the master key passes again afterwards. API 36 keystore2
  answers `containsAlias` with false for a busy daemon (AOSP `AndroidKeyStoreSpi.getKeyMetadata`
  swallows every KeyStoreException) and `load(null)` makes no daemon call, hence the canary. Tink's
  `build()` is never called while a keyset exists and the alias reads as missing. Any other failure
  wipes nothing: the store throws `TokenStorageBusy`, `TokenManager` stays unloaded (not signed out)
  and reports `storage` (busy, failures, since), home shows "Secure storage not ready — retrying"
  and only after 5 failed reads AND 5 minutes busy (re-evaluated by a 30 s ticker) offers a two-tap "Reset sign-in (unsent data on this watch is
  deleted)" (`Graph.resetSignIn`: account clear + store reset), `SyncWorker` returns
  `Result.retry()`, `App` retries the load with backoff, and sign-in is refused ("Secure storage busy,
  try again") before any account clear. Sign-out failures are shown, never swallowed. Sign-in also
  checks `TokenStore.writable` before the clear. `needsSignIn(rejected)` ignores a refusal of a token
  that a sign-in has replaced. The app never
  crash-loops; `SyncWorker` runs every 2 h and after sign-in;
  backups and device transfer are disabled. Build-time
  configuration: `BuildConfig.WGER_BASE_URL`, `WGER_CLIENT_ID`, `HR_SINK_ALLOWED`.
- `:watch` session (Task 9), `session/`:
  - `SessionController` (one per `Graph`) opens today's workout (`kindFor`),
    builds the view model and `SessionHr`, and implements `SessionHooks`: `connectWatch` when the
    session starts (`SyncWorker` leaves that connection open), the Health Services exercise feeding
    `SessionHr`, the foreground `SessionService`, the rest-over vibration, and the upload hold after
    Finish (see Queues), which releases the connection when it ends.
  - Heart-rate line (0.2.1): `HrSource.availability` carries the sensor's state from
    `onAvailabilityChanged` (`HrAvailability`: unknown, acquiring, available, off body, unavailable).
    `hrDisplay` picks `HrDisplay` in this order: heart rate off, then the sensor (off body shows `not on wrist`,
    unavailable shows `no signal`), then no reading yet (`-`), then the reading's age: a reading whose own sample
    time is more than `HR_STALE_AFTER` (15 s) before now is `old` (`112 · old`), otherwise fresh. The
    session and the talk-test screen share `rememberHrDisplay`, whose 1 s ticker lets a number turn old without
    a new sample and is collected with `collectAsStateWithLifecycle`, so it stops while the app is not started
    (the app has no ambient mode). Screen readers say the age or the sensor state.
  - `HealthServicesHrSource`: `ExerciseClient` (health-services-client 1.1.0) with STRENGTH ->
    WEIGHTLIFTING, WALK -> WALKING, RUN -> RUNNING, TREADMILL -> RUNNING_TREADMILL, ELLIPTICAL ->
    ELLIPTICAL, OTHER_CARDIO -> WORKOUT, MOBILITY -> YOGA, each checked against `getCapabilities()`
    (else WORKOUT), data type `HEART_RATE_BPM` when the type supports it, no GPS, no auto-pause; sample
    times from `SampleDataPoint.getTimeInstant(boot)`.
  - `SessionService`: foreground service of type `health` with an `OngoingActivity` (wear-ongoing 1.1.0:
    the day label and a stopwatch from the session start). Without a health permission Android refuses
    the foreground start; the service stops and the session continues in the app without heart rate.
  - Workout model (`:core` `session/Workout.kt`): `Workout` holds one `ExercisePage` per plan entry, the current
    exercise (not stored anywhere; rebuilt from the logs after a restart by spec §5.1, `startWorkout`: the most recent
    matching log's entry if it is open, else the forward rule from it, else the first open entry; with every entry
    done, the All-done page on the most recent log's entry, else the last entry), the session's rest timer and the all-done flag. Every step rule (log a set,
    skip, add a set, adjust a value, the forward rule after a rest, finish) is a pure function of it, over
    `matchedSlots` in `StepEngine`, the one rule that matches logs to planned sets. `SessionViewModel` holds a
    `Workout` inside its `Set` / `Rest` / `ExerciseDone` / `AllDone` states; what a logged set or a finished
    session writes is unchanged from 0.1.2.
  - Screens (`:watch` `session/`): `WorkoutScreen` is the pager (`HorizontalPager`, one page per exercise
    plus the All-done page while no entry is open and no rest runs). The set face and the rest face carry the
    progress dots (`ProgressDots`) and the heart-rate line; the All-done page has neither. `ExercisePage` is the set face (name, `Set 2 / 3`, reps and weight,
    Log) with the same page scrolling down to the adjusters (crown selection, `Crown`), the target lines,
    Add set and Finish workout; a finished exercise shows `Done` and its count; `RestFace` shows the
    countdown ring, heart rate and the next lines and replaces every page's face during a rest. Exercises can
    be done in any order. All strings are plain functions in `SessionText`. `TimedScreen`, the idle prompt
    and the rest of `SessionUi` (`RoundList` for every list screen) are unchanged in behaviour; `SessionRoute`
    switches on the state. Copy from `res/values/talk.xml` (`TalkCopyParityTest` against family-assistant's
    `watch_copy.json`, copied verbatim to `src/test/resources`).
  - Actions name their page: a tap on Log or another button of a page that is not the current one only
    selects that page (it settles on it); only a tap on the current page acts. Log and Skip are 48 dp high,
    37 dp on a 192 dp screen at font scale 1.24 (a known limit: on API 34+ the shortfall comes from the
    four small text lines above).
  - Back: a right swipe on the first page, or a right swipe from the screen's left edge on any page, is
    the back gesture, handled by a pointer handler in `WorkoutScreen` (the library `SwipeToDismissBox`
    broke the pager's own swipes on the emulator). A swipe that does not start at the edge is back only
    when the pager rests on the first page as the finger goes down (settled on page 0, not scrolling, no
    part of page 1 showing): one made while the pager is still leaving page 0 stops or reverses that move
    instead. Back closes the activity and the session keeps running; reopening shows the session again on
    the current exercise's page, or on the All-done page when that exists (spec §5.2). Reopening is a fresh
    `MainActivity` (`onCreate` without saved state) and also a return to the existing one (`onRestart`:
    left with the side button, back from the launcher or the ongoing chip); a configuration change is
    neither.
  - Page changes: the pager reports the wearer's page changes (`onSelectPage`), swipes and also moves made
    without a drag (TalkBack's scroll and page actions); a move the watch makes by itself is never
    reported. A settle no drag claims, off the workout's page, is retried only when the watch's own move
    was cut short (a flag set around its `animateScrollToPage`); otherwise it is the wearer's and reported.
  - Round screens: lists start at the band's top (`roundBand`) and scroll under the round bottom edge
    like every Wear OS list, with no flat cut-off; see the clipping rule in `docs/testing.md`.
  - Fix round 1 (`SessionController`): `open()` is idempotent under a mutex (and the button is
    debounced). Before starting, if another app's exercise is running (`getCurrentExerciseInfo`,
    `OTHER_APP_IN_PROGRESS`) the user chooses "Take over (ends it)" or "Continue without heart rate";
    it is never taken over silently. "Continue without heart rate" is re-checked once when the session
    opens: if the other exercise has ended, heart rate starts after all. Our own leftover exercise (`OWNED_EXERCISE_IN_PROGRESS` with no
    live session, after a crash or kill) is ended on app start, on `open()` and when the service is
    started without a session. An exercise ended by the system (`ExerciseUpdate` state ended, not by
    us) closes the session cleanly ("The watch stopped heart rate tracking; the session was saved").
    A session that ended while its exercise was starting tears the exercise and service down again.
    Without the heart-rate permission the screens say "Heart rate off"; without any `health`
    prerequisite permission the foreground service is not started. `Graph.signedIn` resolves the
    account subject before taking `syncLock` and the gate.
  - `MainActivity` asks for heart rate (`health.READ_HEART_RATE` on API 36, else `BODY_SENSORS`),
    `ACTIVITY_RECOGNITION` and `POST_NOTIFICATIONS` before a session; a refusal still starts it.
- `:watch` tile (Task 10), `tile/`: `TodayTileService` renders `tileModel(today, done, signedIn, firstExercise)`
  (workout: label, first exercise or "N exercises", "· may have changed" when stale, START; rest: no
  button; done: label + " ✓", OPEN; no plan: OPEN; signed out or a busy token store: "Sign in", OPEN, nothing
  of a plan) as plain ProtoLayout. Freshness 30 min; a request whose routine cache is missing or older than
  1 h enqueues the `SyncWorker` one-shot. Both buttons only launch `MainActivity` (START adds
  `start_today=true`, which runs the home Start once: not for a restored activity or a relaunch from recents).
  Account changes: `Graph.requestTileUpdate` (now `TileService.getUpdater().requestUpdate`) runs after every
  sync, sign-in, sign-out, reset and auth state change, and a tile read that overlaps an account-epoch change
  is read again, so the tile never shows the previous account's plan.
- Talk-test recording (Task 10, decision 13), `core/record/RecordHrViewModel` + `watch/record/`: home menu
  "Record heart rate (talk test)". The chat runs the protocol; the watch records only. A WALK Health Services
  exercise (same takeover question and "Heart rate off" as a session), live bpm, a stage clock in stages of
  `talk_stage_minutes` (compiled in, parity-tested) with a two-pulse vibration at each stage end, the text
  "Answer the assistant in chat after each stage", and a full-screen Stop (bottom half, never scrolled away)
  that shows `talk_safety` and ends the recording. Samples go through `BucketBuffer(1)` into
  `HrSink.buffer(null, "talk_test", s)` as they arrive; the end stops the exercise, buffers the open second,
  then `HrSink.record(null, "talk_test")` under `syncLock`. Shared with the session: `AccountGate` (an account change ends it, nothing more written), the idle end
  (30 min without Continue -> "Still recording?" prompt + notification, second buzz at 4 min, end at 5 min),
  the `ELAPSED_REALTIME_WAKEUP` alarm (own request code), and `SessionService` (now shows an `Ongoing` label).
  A partial wake lock (bounded by the idle end) keeps stage ends on time. A session and a recording never
  run together (`SessionController.exclusive`, `OpenResult.Busy` / `RecordOpen.Busy`), and
  `SessionController.reconcile` counts a live recording so it never ends its exercise.
- Task 10 fix round 1:
  - I1: `HrSource.samples` completes after `stop()`; `HealthServicesHrSource` is channel-backed, waits (3 s max)
    for the ended update before clearing its callback, then closes. Both controllers stop the source FIRST
    and join the sample collector (5 s max) before cancelling it, so the final batch reaches the session's /
    recording's HR before the flush.
  - M1: the recording ends by itself at `max_stages` × `stage_minutes` + 2 min (`talk_max_stages` = 8,
    compiled in from the shared `watch_copy.json` since W-18, parity-tested like the rest of the copy); samples
    after that are never stored. The idle end stays as the backstop.
  - M7: that complete end shows a neutral "Recording saved"; `talk_safety` only after a user Stop or an
    early end (idle end, the watch ended the exercise). M4: heart rate that cannot start ends the recording
    ("Heart rate off: the recording ended").
  - M2: `RecordHrController.open` returns `SignedOut` unless signed in. M5: the tile's one-shot sync is
    enqueued at most every 15 min.
  - `SessionService` answers every `startForegroundService` with `startForeground` before any stop (a stop
    while a start is pending only clears it), avoiding `ForegroundServiceDidNotStartInTimeException` on a
    Stop within milliseconds.
- `build-logic` (included build): `HrGate`, the production heart-rate gate, tested with plain JUnit and
  consumed by `watch/build.gradle.kts` through the buildscript classpath.

## Sync Streams (Task 7 Step 1, PowerSync Kotlin 1.15.2)

Checked against the `com.powersync:common:1.15.2` sources jar and a scratch test:

- `SyncOptions(includeDefaultStreams: Boolean = true, ...)` exists ("whether streams that have been
  defined with `auto_subscribe: true` should be synced even when they don't have an explicit
  subscription").
- `PowerSyncDatabase.syncStream(name, parameters).subscribe(ttl, priority)` returns a
  `SyncStreamSubscription`; subscriptions are stored locally, so subscribing before `connect` works.
- `connectWatch(db, connector)` subscribes `watch_gym` and connects with
  `SyncOptions(includeDefaultStreams = false)`. The sync request then carries
  `"streams":{"include_defaults":false,"subscriptions":[{"stream":"watch_gym","parameters":null,"override_priority":null}]}`
  (asserted in `PhoneSimulatorTest.connectWatchSubscribesWatchGymWithoutDefaults`). The fallback
  (accept the defaults) was not needed.
- A `MockEngine` client passed as `SyncClientConfiguration.ExistingClient` (configured with
  `configureSyncHttpClient()`, `@ExperimentalPowerSyncAPI`) can serve the ndjson sync protocol, which
  is how `PhoneSimulatorTest` runs two real clients against one fake service.
- A `SyncWorker` run waits for `awaitCheckpointAfter(lastSyncedAt read before connecting)`, not for
  `waitForFirstSync()`. After the database's first sync, `waitForFirstSync()` returns at once on every
  run, before the new connection has received anything. The Task 13 e2e found this: a republished
  routine never reached the watch. The test is
  `PhoneSimulatorTest.aLaterSyncRunWaitsForTheCheckpointOfItsOwnConnection`.
  Only a connection the run opens itself waits (`connectAndCatchUp`, bounded by the run's budget). A run
  during a session reuses the session's held connection, which is already caught up: it waits for nothing,
  so it never holds `syncLock` for the budget while the session's heart-rate upload needs it
  (`ConnectAndCatchUpTest`, `SyncRunTest`).

## Queues

Two upload queues, each with its own `TokenGate` and its own problem record:

- Sessions and logs: the PowerSync CRUD queue (`ps_crud`), uploaded by `WgerConnector`, one request per op.
- Heart rate: `hr_buffer`, uploaded by `HrSink.upload()`, one row per request (wger's upload endpoint takes no
  batch). A background `SyncWorker` run sends at most `HR_PER_RUN` (300) rows inside its 60 s budget and queues one
  follow-up run when rows remain and the run made progress, judged from the pending count before and after (W-17,
  review R2: a run cut off by the budget still follows up; one that sent nothing never loops). Nothing here waits
  on the other queue.

### What an answer does (0.2.1)

`uploadStatusOf` sorts every status into `SUCCESS` (2xx, the body decides), `KEEP` (401 and 403, the token gate's)
or `TRANSIENT` (everything else). There is no permanent status class.

- Only a 200 (2xx) JSON object with an `error` member refuses. A refused CRUD row is parked in the local-only
  `upload_rejected` table (`RejectedUploads.park`, before its transaction completes, so a transaction that is never
  completed cannot block every later one) and then completed: it is never resent. A refused heart-rate row is
  parked in `hr_buffer` (`status = refused`, `kv["hr_refused"]`), also only by a 2xx `{error}`; a duplicate
  `external_id` is accepted, and a `details.category` error clears the cached category and stops with the rows
  pending. If the park write fails, the CRUD transaction stays queued.
- Everything else stays queued, on both queues: a network error or timeout, any 1xx or 3xx, 400, 404, 405, 410,
  413, 422, every other 4xx, any 5xx, a 2xx that is not a JSON object, and an answer over `MAX_ANSWER_BYTES`
  (64 KiB). Why: a status says what the path, the proxy or the server version did, not that this row is wrong.
  A 404 is the request's path and a 403 its authentication, so neither proves the row bad, with one narrow
  exception (0.2.2): a `manager_workoutlog` PATCH answered with wger's own JSON `{"detail": …}` 404 is parked like a
  2xx `{error}` (see 0.2.2 below). Every other 404 stays queued, including that shape for any other op. The accepted cost: an op that some proxy answers
  413 or 422 for ever blocks the queue behind it, visibly ("The server had a problem").
- 401 and 403 go through the gate on both queues: one token refresh and a retry, then a second refusal asks for
  sign-in (`needsSignIn`) and pauses that queue until a new token exists.
- Success is a 2xx JSON object without `error`, on both queues, as before. Accepted risk: a server that answers
  200 `{}` to something it did not store is believed.
- A misconfigured server that answers 200 `{error}` to every op parks every op: home shows `N items not accepted
  by the server`, and the 30-day purge applies. That is the accepted cost of not blocking the queue for ever.
- Answers are bounded: `HttpStatement.answer` reads at most `MAX_ANSWER_BYTES` of a 2xx body or a 404 body,
  streaming, and reads no body at all for any other status; the category reads (`measurement-category`) and the token request
  use it too. A declared length over the limit is cancelled unread.
- Why it failed is recorded per queue in `kv` (`sync_problem_crud`, `sync_problem_hr`, `SyncHealth`):
  `UNREACHABLE` ("Can't reach the server": an `IOException`), `SERVER_ERROR` ("The server had a problem": a
  non-success status or anything else), `BAD_ANSWER` ("Server not answering properly": a 3xx or a 2xx that is not
  a JSON object). The next success clears the record. A record is written only when it differs. Cancellation and
  a needed sign-in record nothing.

### Foreground first

The upload happens while the app is in front, because Doze starts no background job and gives a background app no
network (`docs/testing.md`, "0.2.1 background-network findings"; a foreground service keeps its network).

- In a session, every logged set (`onQueued`) kicks an upload and `uploadAfterSet` uploads its heart rate: under
  the sync lock (`uploadHrNow` takes it with `tryLock`, so it never waits behind a sync run or an account
  switch), at most `HR_PER_RUN` rows and `HR_IN_SESSION_LIMIT` (20 s), under a `PARTIAL_WAKE_LOCK`
  `wger-wear:set-upload` that is released when that upload returned and the set's `ps_crud` entries have left
  (or no connection is held), or at `SET_UPLOAD_LOCK` (25 s).
- Finish and a talk-test recording's Stop keep the service alive in a hold (`holdUntilDrained`), replacing the old
  two-minute linger. The service is never restarted for it: a foreground service cannot be started from the
  background, so the hold exists only when the service went foreground (`SessionService.isForeground(token)`;
  the service's owner tokens come from `StartLedger`, and a stale owner's stop changes nothing). Otherwise Finish
  (and a talk-test recording's Stop) runs the end steps at once: release, a kick when anything is pending, stop.
  - Order at Finish: the notice is armed, the refusal baseline is read, the wake lock `wger-wear:hold` is acquired
    and the start read on the elapsed clock, then notification 41's text becomes `Syncing…`, then the exercise
    stops and the open heart-rate bucket is recorded.
  - Scope: the workout's own rows, from `crudAfter` (the queue's highest id when the session began) up to the
    next session's `crudAfter` (set when a later session opens while the hold runs), plus its session's pending
    heart-rate rows; a recording's hold waits on its `talk_test` rows from its start (less
    `RECORDING_SCOPE_SKEW_MS`). A session's hold never waits on another session's rows.
  - Bound: `UPLOAD_HOLD` (5 minutes) on the elapsed clock (`g.elapsed`, never the wall clock), under the wake
    lock, whose timeout is `UPLOAD_HOLD + HOLD_WAKE_MARGIN` (30 s) as a backstop. The hold polls every second and
    ends, in this order of precedence, on an account change (`ACCOUNT`), a needed sign-in (`SIGN_IN`), drained
    (`DRAINED`: the scope's rows reached 0 after the Finish-time heart-rate upload returned) or the bound
    (`BOUND`).
  - Heart rate during the hold runs in a child coroutine with its own 1 s ticker that reads the poll's latest
    value, so a slow request never delays the poll. The Finish-time upload is bounded by `HR_FINISH_LIMIT_MS`
    (20 s) and `HR_PER_RUN`; the child then retries while heart-rate rows wait: at once on progress (queue entries
    left, or the last attempt uploaded rows), else after a backoff of 5, 10, 20, 40, then 60 s. Each attempt is
    capped at `HR_ATTEMPT_CAP_MS` (20 s) and at the hold's remaining time.
  - The hold's reads stop at its 5 min bound, but its end does not: the poll's backlog read is bounded by the hold's
    remaining time, while each end step and the end's backlog read take up to `HOLD_STEP_LIMIT` (10 s; a step that
    times out is logged and given up, the rows stay queued). With three steps and the backlog read, the end can run
    about 40 s past the bound, and then the service still stops and the lock is released. The wake lock times out
    at the bound plus `HOLD_WAKE_MARGIN` (30 s), so it can lapse about 10 s before the service stops, which is
    harmless.
  - End steps, in one non-cancellable `finally` that always runs (the hold is launched `ATOMIC`) and logs `hold
    end <reason>`: cancel and join the heart-rate child, release the connection (a session's; a worker opens its
    own), kick an upload when anything is pending (the process is still foreground), stop the service with the
    owner's token, then release the wake lock. Each step is guarded so one failing step never skips the rest. A
    hold that was cancelled or threw before it decided ends as `ERROR`, with the same steps.
  - An error in the hold never leaves the service up: the steps run whatever happened.
- Kicks (`KickFrom`): the app coming forward (`MainActivity.onStart`, `APP_OPEN`), the app starting (`APP_START`),
  the tile (`TILE`; any tile view while something is pending enqueues the one-shot), the hold's end (`HOLD_END`),
  a logged set or a Finish (`USER`) and the end screen (`END_SCREEN`: on resume and then every
  `END_SCREEN_KICK_EVERY_MS` (30 s) while rows are pending, the screen is visible and no hold runs).
  `kickPolicy`: a running job is never replaced; a tile view or an app start keep a job waiting out its backoff
  (the worker causes both itself), every other kick replaces a waiting job and so undoes the backoff.
- Notification 43 (`UploadNotice`, channel `uploads`, `IMPORTANCE_DEFAULT`, dismissible) says `Open wger to
  finish uploading`. `arm()` at Finish or Stop returns a serial; the controller calls `holdEnded(serial)` when
  that finish's hold ended (at once when there was none), and `disarm()` when a new session or recording starts.
  The notice is posted once per finish when it is armed, its hold ended, rows are still pending, the person has
  left the app and nothing is running. "Left" is `PresenceTracker`: the activity stopped with the screen on, was
  finished, or the screen woke to something else (the watch face); the screen turning off inside the app is not
  leaving. Nothing pending cancels the notice but keeps the arm, since rows may be queued during the hold. A stale
  serial never counts for a newer finish. The arm lives in memory: if the process dies in the hold no notice is
  posted and the persisted kick still uploads.
- The end screen shows `Syncing…` while anything is pending (with a server problem's words under it; an
  unreachable server is the watch being away from a network and is not told), `Everything uploaded ✓` once
  nothing is pending and the Finish-time heart-rate step has returned (`FinishState.hrRecorded`: until then its last
  bucket is not queued yet, so the screen says `Syncing…`; a session without heart rate has it at once), and the refusals since Finish on both queues. Home shows what waits (`1 set waiting to upload`,
  `N sets ...`, `Workout data waiting to upload`), why (only while pending) and `N items not accepted by the
  server`.
- Expired heart-rate rows are counted and shown: the 30-day purge records the pending rows it drops in
  `kv["hr_expired"]` and `kv["hr_expired_at"]`, and home shows `HR too old to upload` for 30 days after the last
  expiry (after `HR stays on the watch` and `HR not accepted by server` in precedence).

### Background: best effort

Doze starts no job and gives a background app no network, so background upload is only a backstop.

- The one-shot (`wger-sync-once`) is a regular job (never expedited) with `BackoffPolicy.EXPONENTIAL` from 30 s
  (WorkManager caps it at 5 h) and a connected-network constraint. A run that leaves anything pending while signed
  in returns `Result.retry()` (`afterRun`; parked rows do not count as pending). The periodic job still runs every
  2 h. Nothing here starts a foreground service, because a service cannot be started from the background.
- A stopped run is not a server problem: if WorkManager stops a run, an `UNREACHABLE` record it wrote while being
  cut off is put back to the run-start value (`restoreAfterStop`). The rows stay queued either way.
- No second connection during a session: a run does not connect while the session holds the connection, and does
  not disconnect it.

## Final fix wave (2026-10-26)

- End marker (shared contract with family-assistant): a workout session ended by the idle timeout (no
  answer to "Still training?") gets `[coach-watch ended=idle]` appended to its `notes`. The marker is
  written by `GymStore.finish` in the same write transaction as `datetime_end`, after any existing text
  (newline-separated, never twice), and also when a later end already won. A Finish, also from the idle
  prompt, and the watch ending the exercise write none. An idle-ended session closes no run, interval,
  mobility or strength day.
- Copy (W-18): `talk_max_stages` replaces the watch's private copy of the talk-test protocol
  (`talk.xml` is checked against family-assistant's `watch_copy.json`, copied verbatim to
  `src/test/resources`).
- Stopping heart rate is bounded everywhere: `HealthServicesHrSource.stop` bounds `endExercise` and
  `clearUpdateCallback` (2 s each) and the ended-update wait (3 s); both controllers bound the whole
  stop (`SessionController.STOP_LIMIT`, 8 s) before the 5 s drain and always cancel the collector;
  `RecordHrViewModel` bounds `onStopping` (15 s) and flushes and records regardless.
- `SessionService` counts unanswered `startForegroundService()` calls (`StartLedger`) and stops itself
  with `stopSelf(startId)`, so a start that lands while an earlier answer decides to stop is kept.
- Session reuse and clock skew: a start up to 5 min after the watch's now still counts as started. An
  end always counts, even one ahead of the watch's clock (a phone whose clock runs ahead): the e2e
  showed that treating a near-future end as open reopened a session the phone had just ended, against
  ruling T13-session. Residual (T13 N2): Flutter may log into a session whose end covers its log time;
  the watch then opens its own. Limitation: a session with no start time matches only through the
  local-only `date` column, which only this watch writes, so a timeless session made elsewhere (wger
  web, by hand) is never joined; the watch opens its own. Gym mode on the watch and in Flutter always
  writes a start.
- Sign-out revokes the refresh token and then the access token (RFC 7009 `token_type_hint`), each
  best effort, after the local clear.
- Debug test tokens (`testAccessToken` / `testRefreshToken` extras) are read only by a debug build
  whose `WGER_BASE_URL` host is `10.0.2.2`, `localhost` or `127.0.0.1`.
- Residual, accepted (B-M6): `MainActivity` is the exported launcher, so any app on the watch can
  send it `start_today=true`. That only does what the tile's START does: it opens today's workout
  through `SessionController.open`, and a heart-rate permission prompt is shown if needed. The
  cost is a nuisance session (an exercise and battery), never a write the user did not make.

### Data at rest on the watch

- The PowerSync database `wger-watch.db` (synced routine, sessions and logs; the local-only
  `hr_buffer`, `routine_cache`, `exercise_names`, `kv`) is plain SQLite in the app's
  private credential-encrypted storage: protected by Android file-based encryption (unreadable until
  the first unlock after boot), the app sandbox, and the disabled backup and device transfer
  (`allowBackup="false"`, `data_extraction_rules.xml` excludes everything). There is no app-level
  encryption of this file.
- The tokens are the only app-level encrypted data (Tink AES-256-GCM, Keystore-wrapped keyset).
- `upload_rejected` (0.2.1): every CRUD upload the server refused, with the request body sent (`sent`, which is
  personal data: workout sets and times) and the server's error text. Local only, never uploaded, no in-app
  viewer. Rows are purged 30 days after parking (`REJECTED_KEEP_DAYS`, by every `SyncWorker` run) and cleared at
  sign-out, account switch and "Reset sign-in".
- The per-queue problem records and the expired-heart-rate counts live in `kv`, which sign-out clears too.
- Heart rate: accepted rows are deleted at once; parked (`refused`) and pending rows older than 30
  days are purged by every `SyncWorker` run, also while the upload is paused for a sign-in or an
  outage, with the dropped count logged (W-13). Each pending row the purge drops is added to
  `kv["hr_expired"]` and shown on home for 30 days. So no bpm row stays on the watch for more than about
  30 days and 2 hours.
- Sign-out (and an account switch) clears everything above.
- Upgrading from 0.1.1 (W1): the `safety_block` table left the schema. PowerSync's `updateSchema`
  drops a table that is no longer in the schema, so the orphaned `ps_data_local__safety_block`
  table, its view and its triggers are gone after the first open (checked on PowerSync Kotlin
  1.15.2: `sqlite_master` lists them before `updateSchema` and none after;
  `SchemaTest.anOldInstallUpgradesAndStartsASession` covers the upgrade and a start).

## W1 (2026-11): warnings removed

Version 0.1.2 (versionCode 3) removes every warning, check and block from the workout flow. Gone:

- the cap and RIR check on a set (`checkSet` and its "Log anyway" / "Fix" warning): a set is logged as entered;
- the start check ("any symptoms right now?") and its stop path;
- the "Symptoms — stop" action on every session screen and on the talk-test recording, and the same-day
  block it wrote (the local `safety_block` table);
- the stop session (`[coach-watch stop=symptoms]`) and the `[coach-watch ended=symptoms]` end marker;
- the kid rule (`kid=1`, `ParentFirst`);
- the routine-marker parser: a `[coach-watch ...]` line in a routine description is plain text the watch
  ignores;
- `SafetyCopy` and `safety.xml` (replaced by `TalkCopy` and `talk.xml`) and `Guards.kt` (now `Kinds.kt`).

Server data written by 0.1.1 can still carry `[coach-watch stop=symptoms]` stop sessions and
`ended=symptoms` notes: they are history, and a stop session is neither joined for new logging nor a
block (`GymStoreTest.anOldStopSessionIsNeverJoinedAndNeverBlocks`).

Kept: two-tap Finish, "All sets done" with Add set, the idle end (`[coach-watch ended=idle]`), a
phone-ended session ("Done today"), heart-rate recording and upload, account-switch safety, and the crown
adjusting weight, reps and RIR (a number the person enters, not a rule). `TakeOverScreen` stays: it picks
the heart-rate source when another app holds the sensor, and is not a safety check.

## 0.2.2: carry-over and fixing a logged set

**Carry-over (Goal 1).** Within one session, per page (slot entry), a later set starts at what was just logged.
The source is the newest matched log of that page. A weight carries only when `log.weightUnit == target.weightUnit`
(both null counts as equal); a null or other unit leaves the plan's weight, and a log with no weight leaves it too.
Reps carry only in the page's own reps unit, the same way; RIR always carries. `adjustedPages` marks a page whose
open set the owner adjusted by hand: a count change (a phone log or delete) re-carries and clears the mark, and an
adjustment made after the carry survives a Save. Start and rejoin run the same rule, so they agree, and Add set on a
finished exercise carries from its newest log instead of resetting to the plan. Nothing is stored; the next session
starts from the plan.

**Done sets and the scroll origin.** A page with logged sets shows them as a block above the face, one row
`✓ Set N · <values>` each (`logValues`, in the row's own unit, `kg` or `lb`; another or no unit shows the bare
number). Rows in pounds or kilograms whose unit matches the page's, or with no weight and no unit, are buttons that open
the edit (a kg row steps 2.5, a lb row 5); the rest are read-only. The page opens on its face, not on the done sets; a
logged set or a rest start returns to the face; the crown turned back, or a swipe down, reveals the sets. The hint is not a line in the
face: it is the leading segment of the page's curved `TimeText`, `▲N · <time>`, with the content description "N sets
done above", and only on a page with done sets (owner decision; the planned copy `▲ N sets done` is superseded). A
full-width hint did not fit the round edge at 192 dp and font scale 1.24.

**Edit state.** `EditSet` is a `SessionState.Strength` state, so the session, its rest timer and the rest wake lock
(now on the `g.wakeLocks` seam) continue underneath: a rest that runs out while editing still buzzes, and does not
close the edit. Leaving the edit shows the next set. Save recomputes the open set's carried values when the edited log
is the newest and the page was not adjusted. The edit screen has − / + only; the crown scrolls it. Back on the edit
screen: on `wear36` the window delivers both the middle and the edge swipe to `OnBackPressedDispatcher`, so the main
`EditBackHost` design is used: it leaves the edit without saving and does not finish the activity.

**The write.** `GymStore.updateLog` is one fixed UPDATE of the existing `manager_workoutlog` row
(`WHERE id = ? AND session_id = ? AND weight_unit_id IS ? AND repetitions_unit_id IS ?`: nothing is written unless
the row's weight and reps units are still the ones the edit read; bound parameters only; units are never written),
and PowerSync's `powersync_diff` makes the CRUD entry one PATCH of only the changed columns among `repetitions`, `weight` and `rir`.
An unchanged Save, a missing row, a row of another session, a row whose weight or reps unit changed or a changed
account writes nothing. An edit counts as one waiting set in the upload lines.

**Queues.** A `manager_workoutlog` PATCH answered with wger's own not-found reply (status 404, `application/json`,
a JSON object with a `"detail"` string, read under `MAX_ANSWER_BYTES`) is parked through the refused-upload path
(`upload_rejected`), so the queue moves on. Any other 404 (HTML, empty, proxy, wrong base URL), any PUT and any PATCH
of another table stays queued. Measured on local wger 2.7.0: a PATCH of a missing row answers 200 with no error and
creates nothing, so this parking is defensive only, for servers that answer 404. The narrowed accepted risk is listed
under "Departures from the spec" of the 0.2.2 plan.

**Stale-plan kick.** Opening the app with a plan older than `STALE_AFTER` (1 h) kicks one sync, throttled to one per
`STALE_AFTER` per process and with `KEEP`, so repeated opens offline do not restart a backing-off job. The pending
upload kick is unchanged.

**Gated clocks.** The timed screen's and the talk test's 500 ms clocks run only while the screen is shown
(lifecycle-gated), so they stop with the screen off and are right when it comes back.

**Snapshot failures.** A sync run whose problem snapshot read fails retries through WorkManager backoff instead of
dropping the bookkeeping.
