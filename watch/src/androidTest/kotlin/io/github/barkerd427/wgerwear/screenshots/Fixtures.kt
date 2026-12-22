package io.github.barkerd427.wgerwear.screenshots

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import io.github.barkerd427.wgerwear.auth.SignInActions
import io.github.barkerd427.wgerwear.auth.SignInScreen
import io.github.barkerd427.wgerwear.core.auth.DeviceCode
import io.github.barkerd427.wgerwear.core.auth.DeviceFlowFailed
import io.github.barkerd427.wgerwear.core.model.ExerciseKind
import io.github.barkerd427.wgerwear.core.record.NOTE_IDLE_RECORDING
import io.github.barkerd427.wgerwear.core.record.RecordState
import io.github.barkerd427.wgerwear.core.session.Field
import io.github.barkerd427.wgerwear.core.session.HrDisplay
import io.github.barkerd427.wgerwear.core.session.NOTE_IDLE
import io.github.barkerd427.wgerwear.core.session.SessionState
import io.github.barkerd427.wgerwear.home.HomeScreen
import io.github.barkerd427.wgerwear.home.HomeState
import io.github.barkerd427.wgerwear.home.HomeUi
import io.github.barkerd427.wgerwear.record.RecordHrScreen
import io.github.barkerd427.wgerwear.record.talkCopy
import io.github.barkerd427.wgerwear.core.session.RestTimer
import io.github.barkerd427.wgerwear.core.session.Workout
import io.github.barkerd427.wgerwear.core.session.openEdit
import io.github.barkerd427.wgerwear.core.session.resting
import io.github.barkerd427.wgerwear.core.session.startWorkout
import io.github.barkerd427.wgerwear.core.sync.LogRow
import io.github.barkerd427.wgerwear.session.FIXTURE_DAY
import io.github.barkerd427.wgerwear.session.fixtureLogs
import io.github.barkerd427.wgerwear.session.phoneKgRow
import java.time.Instant
import io.github.barkerd427.wgerwear.core.sync.SyncProblem
import io.github.barkerd427.wgerwear.core.sync.UploadBacklog
import io.github.barkerd427.wgerwear.session.ALL_UPLOADED
import io.github.barkerd427.wgerwear.session.AllDonePage
import io.github.barkerd427.wgerwear.session.SYNCING
import io.github.barkerd427.wgerwear.session.uploadLines
import io.github.barkerd427.wgerwear.session.EditActions
import io.github.barkerd427.wgerwear.session.EditSetScreen
import io.github.barkerd427.wgerwear.session.ExercisePageScreen
import io.github.barkerd427.wgerwear.session.SAVE
import io.github.barkerd427.wgerwear.session.FINISH
import io.github.barkerd427.wgerwear.session.FINISH_BUTTON_TAG
import io.github.barkerd427.wgerwear.session.TAKE_OVER
import io.github.barkerd427.wgerwear.session.FINISH_CONFIRM
import io.github.barkerd427.wgerwear.session.FINISH_WORKOUT
import io.github.barkerd427.wgerwear.session.LONG_DAY_NAMES
import io.github.barkerd427.wgerwear.session.NAMES
import io.github.barkerd427.wgerwear.session.PAGE_SCROLL_TAG
import io.github.barkerd427.wgerwear.session.WorkoutActions
import io.github.barkerd427.wgerwear.session.adjusterTag
import io.github.barkerd427.wgerwear.session.heavyWorkout
import io.github.barkerd427.wgerwear.session.longDay
import io.github.barkerd427.wgerwear.session.longNames
import io.github.barkerd427.wgerwear.session.restLongNames
import io.github.barkerd427.wgerwear.session.restLongWorkout
import io.github.barkerd427.wgerwear.session.workout
import io.github.barkerd427.wgerwear.session.HR_OFF
import io.github.barkerd427.wgerwear.session.IdlePromptScreen
import io.github.barkerd427.wgerwear.session.Message
import io.github.barkerd427.wgerwear.session.TakeOverScreen
import io.github.barkerd427.wgerwear.session.TimedScreen
import kotlinx.coroutines.awaitCancellation

/**
 * One screen of the app with fixture state, for the screenshots (`ScreenScreenshotsTest`) and the
 * clipping test (`ClippingTest`). Both show [content] inside the app's `MaterialTheme` + `AppScaffold`,
 * run [steps], then expect [mustShow] (a substring of some text) on screen.
 */
class Fixture(
    /** The PNG name in docs/screenshots, without ".png". */
    val name: String,
    /** A text that proves the screen is up, shown as the screen first appears (after [steps]). */
    val mustShow: String,
    /** false: reached by scrolling; screenshot only, never clip-checked (unless [atEnd]). */
    val firstAppearance: Boolean = true,
    /**
     * true: a list screen scrolled to its very end by [steps] ([firstAppearance] false); clip-checked like a
     * first appearance, so the last rows are checked at rest at the end (nothing scrolls them clear any more).
     */
    val atEnd: Boolean = false,
    /**
     * true: the screen opens scrolled below its start on purpose (an exercise page with logged sets opens on its
     * face). Clip-checked as it appears, at that position; scrolling back must then move it.
     */
    val opensScrolled: Boolean = false,
    /**
     * true: a screen scrolled to its very top by [steps] ([firstAppearance] false); clip-checked there at rest, and
     * scrolling back must not move it.
     */
    val atStart: Boolean = false,
    /** Taps or scrolls after the first composition. */
    val steps: (ComposeContentTestRule) -> Unit = {},
    /**
     * A text that proves the fixture's own state when [mustShow] alone does not (another fixture shows it
     * too) and the proof is below the fold in some size or font scale: asserted after scrolling to it.
     */
    val proves: String? = null,
    val content: @Composable () -> Unit,
) {
    override fun toString(): String = name
}

/** The sign-in actions: nothing ever completes; [deviceStart] defaults to a made-up code on the dev URL. */
private fun signIn(
    deviceStart: suspend () -> DeviceCode = {
        DeviceCode("redacted", "WXYZ-2345", "http://10.0.2.2:8000/identity/o/device", null, 5, 300)
    },
): SignInActions = SignInActions(
    phone = { awaitCancellation() },
    deviceStart = deviceStart,
    deviceAwait = { awaitCancellation() },
    testToken = null,
    onSignedIn = {},
)

/**
 * Taps the button labelled [text], scrolling the list to it first when it is below the fold. Nothing
 * scrolls back: the state the tap leads to is shown (and checked) as the user sees it.
 */
private fun click(text: String): (ComposeContentTestRule) -> Unit = { rule ->
    val list = rule.onAllNodes(hasScrollToNodeAction()).fetchSemanticsNodes().isNotEmpty()
    if (list) rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text))
    rule.onNodeWithText(text).performClick()
}

/** Scrolls the exercise page to its very top: the sets done so far. */
private val toTop: (ComposeContentTestRule) -> Unit = { rule ->
    rule.onNodeWithTag(PAGE_SCROLL_TAG).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, -100_000f) }
}

/** Scrolls the screen's list to its very end. */
private val toEnd: (ComposeContentTestRule) -> Unit = { rule ->
    rule.onNode(hasScrollToNodeAction()).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 100_000f) }
}

/**
 * Asserts the fixture is up: [Fixture.mustShow] as shown, then [Fixture.proves] (scrolled to when it is
 * in a list). Leaves the list scrolled: callers check clipping and take screenshots before this.
 */
fun Fixture.assertShown(rule: ComposeContentTestRule) {
    rule.onNodeWithText(mustShow, substring = true).assertExists()
    val proof = proves ?: return
    if (rule.onAllNodes(hasScrollToNodeAction()).fetchSemanticsNodes().isNotEmpty()) {
        rule.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(proof, substring = true))
    }
    rule.onNodeWithText(proof, substring = true).assertExists()
}

/** The page of [w]'s current exercise, the pager resting on it, at 112 bpm. */
@Composable
private fun Exercise(w: Workout, names: Map<Long, String> = NAMES, hr: HrDisplay = HrDisplay.Fresh(112), now: () -> Long = SystemClock::elapsedRealtime) =
    ExercisePageScreen(w, w.current, names, hr = hr, active = true, actions = WorkoutActions(), now = now)

@Composable
private fun Home(state: HomeState, footer: String? = null, notice: String? = null, uploads: List<String> = emptyList()) =
    HomeScreen(HomeUi(state, footer, uploads), onSignIn = {}, onSignOut = {}, notice = notice)

@Composable
private fun Record(state: RecordState, hr: HrDisplay = HrDisplay.Waiting, nowElapsedMs: Long? = null) =
    RecordHrScreen(state, hr = hr, nowElapsedMs = nowElapsedMs, onStop = {}, onContinue = {}, onClose = {})

/**
 * Every screen of the app with fixture state. Later tasks append their screens here. Not covered: the
 * two states that show only a progress spinner and no text (the session's `Idle`, home's `Loading`).
 */
val FIXTURES: List<Fixture> = listOf(
    // SignInScreen: Idle, Phone, Starting, Code, Failed.
    Fixture("sign-in", "Use a code instead") { SignInScreen(signIn()) },
    Fixture("sign-in-on-phone", "Continue on your phone", steps = click("Sign in on phone")) { SignInScreen(signIn()) },
    Fixture("sign-in-starting", "Getting a code", steps = click("Use a code instead")) {
        SignInScreen(signIn(deviceStart = { awaitCancellation() }))
    },
    Fixture("sign-in-code", "Enter WXYZ-2345", steps = click("Use a code instead")) { SignInScreen(signIn()) },
    Fixture("sign-in-failed", "The code expired", steps = click("Use a code instead")) {
        SignInScreen(signIn(deviceStart = { throw DeviceFlowFailed("expired_token") }))
    },
    // HomeScreen: SignIn (both), Workout (plain; stale with a footer; with a notice), Rest, NoPlan,
    // PartlyUnreadable, Done, StorageBusy (both).
    Fixture("home-signed-out", "Sign in") { Home(HomeState.SignIn(expired = false)) },
    Fixture("home-sign-in-again", "sign in again") { Home(HomeState.SignIn(expired = true)) },
    Fixture("home-today", "Push A") { Home(HomeState.Workout("Push A", "Bench press", stale = false)) },
    Fixture("home-today-stale", HomeUi.MAY_HAVE_CHANGED) {
        Home(HomeState.Workout("Push A", "Bench press", stale = true), footer = HomeUi.HR_REFUSED)
    },
    Fixture("home-nothing-today", "Nothing to start today") {
        Home(HomeState.Workout("Push A", null, stale = false), footer = HomeUi.HR_LOCAL, notice = "Nothing to start today")
    },
    // Task 7: the longest upload lines (the count, the longest problem, the refused count) above the footer.
    Fixture("home-uploads-long", "12 sets waiting to upload") {
        Home(
            HomeState.Workout("Push A", "Bench press", stale = false),
            footer = HomeUi.HR_EXPIRED,
            uploads = listOf("12 sets waiting to upload", "Server not answering properly", "12 items not accepted by the server"),
        )
    },
    // 0.2.1: the usual upload lines, from the app's own text functions: one set waiting, the server unreachable.
    Fixture("home-uploads", "1 set waiting to upload") {
        Home(HomeState.Workout("Push A", "Bench press", stale = false), uploads = uploadLines(UploadBacklog(1, 1, 0, 0, SyncProblem.UNREACHABLE)))
    },
    Fixture("home-rest-day", "Rest day") { Home(HomeState.Rest(stale = false)) },
    Fixture("home-no-plan", "No plan") { Home(HomeState.NoPlan) },
    Fixture("home-partly-unreadable", HomeUi.PARTLY_UNREADABLE) { Home(HomeState.PartlyUnreadable) },
    Fixture("home-done", "Done") { Home(HomeState.Done) },
    Fixture("home-storage-not-ready", HomeUi.RESET) { Home(HomeState.StorageBusy(resetOffered = true)) },
    Fixture("home-storage-busy", HomeUi.STORAGE_BUSY) { Home(HomeState.StorageBusy(resetOffered = false)) },
    // The session (SessionRoute's branches) and the takeover question before it.
    Fixture("take-over", "Another app") { TakeOverScreen(onChoice = {}) },
    // The rest face (Task 4): the clock is fixed at 0, so the countdown reads the rest's full length.
    Fixture("rest", "Next: set 3 / 3", opensScrolled = true) { Exercise(workout(2, 0, 0).resting(RestTimer(120_000, 120, false)), now = { 0L }) },
    Fixture("rest-default", "Rest (default)", opensScrolled = true) {
        Exercise(workout(2, 0, 0).resting(RestTimer(90_000, 90, true)), hr = HrDisplay.Off, now = { 0L })
    },
    Fixture("rest-face-hr-off-wrist", "♥ not on wrist", opensScrolled = true) {
        Exercise(workout(2, 0, 0).resting(RestTimer(120_000, 120, false)), hr = HrDisplay.OffWrist, now = { 0L })
    },
    Fixture("rest-next-exercise", "Seated cable row", opensScrolled = true) {
        Exercise(workout(3, 0, 0).resting(RestTimer(120_000, 120, false)), now = { 0L })
    },
    Fixture("rest-long", "100 × 10000 lb", opensScrolled = true) { Exercise(restLongWorkout(), restLongNames, now = { 0L }) },
    Fixture("timed", "Planned 30 min") {
        val started = remember { SystemClock.elapsedRealtime() - (12 * 60 + 34) * 1000L }
        TimedScreen(SessionState.Timed(ExerciseKind.WALK, 30, "Heart rate 120–135 bpm", started), hr = HrDisplay.Fresh(128), onFinish = {})
    },
    Fixture("timed-hr-stale", "♥ 128 bpm · old") {
        val started = remember { SystemClock.elapsedRealtime() - (12 * 60 + 34) * 1000L }
        TimedScreen(SessionState.Timed(ExerciseKind.WALK, 30, "Heart rate 120–135 bpm", started), hr = HrDisplay.Stale(128), onFinish = {})
    },
    Fixture("timed-hr-off", HR_OFF) {
        val started = remember { SystemClock.elapsedRealtime() - 65_000L }
        TimedScreen(SessionState.Timed(ExerciseKind.WALK, null, "", started), hr = HrDisplay.Off, onFinish = {})
    },
    // The exercise pages (Task 3): set face, finished face, dots, the All-done page and the scrolled page.
    Fixture("set-face", "Set 2 / 3", opensScrolled = true) { Exercise(workout(3, 1, 0, current = 1)) },
    Fixture("set-face-hr-stale", "♥ 112 · old", opensScrolled = true) { Exercise(workout(3, 1, 0, current = 1), hr = HrDisplay.Stale(112)) },
    Fixture("set-face-hr-off-wrist", "♥ not on wrist", opensScrolled = true) { Exercise(workout(3, 1, 0, current = 1), hr = HrDisplay.OffWrist) },
    Fixture("set-face-hr-no-signal", "♥ no signal", opensScrolled = true) { Exercise(workout(3, 1, 0, current = 1), hr = HrDisplay.NoSignal) },
    Fixture("set-face-long", "Log") { Exercise(heavyWorkout(), longNames) },
    Fixture("dots-partly-done", "Set 2 / 3", opensScrolled = true) { Exercise(longDay(5, current = 2, 3, 3, 1), LONG_DAY_NAMES) },
    Fixture("exercise-done", "Done", opensScrolled = true) { Exercise(workout(3, 1, 0, current = 0)) },
    // Task 4: the sets done so far, above the face, scrolled to the page's top.
    Fixture("done-sets", "✓ Set 1", firstAppearance = false, atStart = true, steps = toTop, proves = "100 × 10000 lb") {
        val big = LogRow("phone-big", 2, 1002, 100.0, 10000.0, null, Instant.EPOCH.plusSeconds(99), 2)
        Exercise(startWorkout(FIXTURE_DAY, fixtureLogs(3, 2, 0) + big).copy(current = 1))
    },
    Fixture("done-sets-rest", "✓ Set 1", firstAppearance = false, atStart = true, steps = toTop) {
        Exercise(workout(2, 0, 0).resting(RestTimer(120_000, 120, false)), now = { 0L })
    },
    Fixture("done-sets-read-only", "12 × 40 kg", firstAppearance = false, atStart = true, steps = toTop) {
        Exercise(startWorkout(FIXTURE_DAY, fixtureLogs(3, 1, 0) + phoneKgRow()).copy(current = 1))
    },
    // Task 5: the edit screen of a logged set (set 1 of the Seated cable row), at its top and its end; a phone row of 100 × 10000 lb.
    Fixture("edit-set", "Edit set 1") { EditSetScreen(SessionState.EditSet(workout(3, 2, 0, current = 1).openEdit(1, "log-4")), EditActions()) },
    Fixture("edit-set-end", SAVE, firstAppearance = false, atEnd = true, steps = toEnd) {
        EditSetScreen(SessionState.EditSet(workout(3, 2, 0, current = 1).openEdit(1, "log-4")), EditActions())
    },
    Fixture("edit-set-heavy", "10000 lb") {
        val big = LogRow("phone-big", 2, 1002, 100.0, 10000.0, null, Instant.EPOCH.plusSeconds(99), weightUnit = 2, repsUnit = 1)
        EditSetScreen(SessionState.EditSet(startWorkout(FIXTURE_DAY, fixtureLogs(3, 1, 0) + big).copy(current = 1).openEdit(1, "phone-big")), EditActions())
    },
    Fixture("edit-set-kg", "102.5 kg") {
        val kgDay = FIXTURE_DAY.copy(entries = FIXTURE_DAY.entries.map { it.copy(target = it.target.copy(weightUnit = 1)) })
        val row = LogRow("phone-kg-heavy", 2, 1002, 12.0, 102.5, 2.0, Instant.EPOCH.plusSeconds(99), weightUnit = 1, repsUnit = 1)
        EditSetScreen(SessionState.EditSet(startWorkout(kgDay, fixtureLogs(3, 1, 0) + row).copy(current = 1).openEdit(1, "phone-kg-heavy")), EditActions())
    },
    Fixture("all-sets-done", "All sets done") { AllDonePage(workout(3, 3, 3).copy(onAllDone = true), active = true, WorkoutActions()) },
    Fixture("finish-confirm", FINISH_CONFIRM, steps = click(FINISH_WORKOUT)) {
        AllDonePage(workout(3, 3, 3).copy(onAllDone = true), active = true, WorkoutActions())
    },
    Fixture("set-adjusters", "3 sets", firstAppearance = false, steps = { rule ->
        rule.onNodeWithTag(adjusterTag(Field.RIR)).performScrollTo()
        rule.onNodeWithTag("${adjusterTag(Field.WEIGHT)}-value").performClick()
        // The screenshot is of the rows on screen, not merely in the tree.
        Field.entries.forEach { rule.onNodeWithTag(adjusterTag(it)).assertIsDisplayed() }
    }) { Exercise(workout(3, 1, 0, current = 1)) },
    Fixture("set-scroll-bottom", FINISH_WORKOUT, firstAppearance = false, steps = { rule ->
        rule.onNodeWithTag(PAGE_SCROLL_TAG).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 100_000f) }
    }) { Exercise(workout(3, 1, 0, current = 1)) },
    Fixture("finish-armed-open", "2 not done · tap again", firstAppearance = false, steps = { rule ->
        rule.onNodeWithTag(PAGE_SCROLL_TAG).performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 100_000f) }
        rule.onNodeWithTag(FINISH_BUTTON_TAG).performClick()
    }) { Exercise(workout(3, 1, 0, current = 1)) },
    // The list screens with the most rows, scrolled to the very end: their last rows are clip-checked at rest.
    Fixture("home-today-end", "Sign out", firstAppearance = false, atEnd = true, steps = toEnd) {
        Home(HomeState.Workout("Push A", "Bench press", stale = true), footer = HomeUi.HR_REFUSED, notice = "Nothing to start today")
    },
    Fixture("still-training-end", FINISH, firstAppearance = false, atEnd = true, steps = toEnd) {
        IdlePromptScreen(onContinue = {}, onFinish = {})
    },
    Fixture("take-over-end", TAKE_OVER, firstAppearance = false, atEnd = true, steps = toEnd) { TakeOverScreen(onChoice = {}) },
    Fixture("sign-in-code-end", "Use a code instead", firstAppearance = false, atEnd = true, steps = { rule ->
        click("Use a code instead")(rule) // the code screen; its last row is that same button, below the spinner
        toEnd(rule)
    }) { SignInScreen(signIn()) },
    Fixture("finished-end", "Close", firstAppearance = false, atEnd = true, steps = toEnd) { Message("Session saved\n$NOTE_IDLE", onClose = {}) },
    // Task 7: the end screen while uploads wait, with the longest problem and a refusal count.
    Fixture("finished-syncing", "Syncing…") {
        Message("Session saved", onClose = {}, lines = listOf("Syncing…", "Server not answering properly", "12 items not accepted by the server"))
    },
    Fixture("finished-syncing-plain", SYNCING) { Message("Session saved", onClose = {}, lines = listOf(SYNCING)) },
    Fixture("finished-uploaded", ALL_UPLOADED) { Message("Session saved", onClose = {}, lines = listOf(ALL_UPLOADED)) },
    Fixture("finished", "Session saved") { Message("Session saved", onClose = {}) },
    Fixture("finished-idle", NOTE_IDLE) { Message("Session saved\n$NOTE_IDLE", onClose = {}) },
    Fixture("still-training", "Still training?") { IdlePromptScreen(onContinue = {}, onFinish = {}) },
    Fixture("done-today", "Done today") { Message("Done today ✓", onClose = {}) },
    Fixture("session-ended", "Session ended") { Message("Session ended: the wger account changed", onClose = {}) },
    // RecordHrScreen: Idle, Recording, IdlePrompt, Stopped (Stop; idle end with its note), Ended.
    Fixture("talk-test-idle", "Talk test") { Record(RecordState.Idle) },
    Fixture("talk-test-recording", "Stage 2") {
        val copy = talkCopy(LocalResources.current)
        Record(RecordState.Recording(0, copy.talkStageMinutes), hr = HrDisplay.Fresh(112), nowElapsedMs = copy.talkStageMinutes * 60_000L + 65_000)
    },
    Fixture("talk-test-still", "Still recording?") { Record(RecordState.IdlePrompt(0, 3), nowElapsedMs = 400_000) },
    Fixture("talk-test-stop", "Stop now") { Record(RecordState.Stopped(talkCopy(LocalResources.current).talkSafety)) },
    // The idle note is below the fold at 192 dp and at the largest font: "Stop now" shows, the note is scrolled to.
    Fixture("talk-test-idle-end", "Stop now", proves = NOTE_IDLE_RECORDING) {
        Record(RecordState.Stopped(talkCopy(LocalResources.current).talkSafety, NOTE_IDLE_RECORDING))
    },
    Fixture("talk-test-ended", "the recording ended") { Record(RecordState.Ended) },
)
