# Screenshots (0.2.2)

wger Wear 0.2.2 on the `wear36` emulator (Wear OS 6, round, 454x454 px), cut to the round screen. Synthetic
data only: the `TestPlans` day (Push A / Bench press), a fake test sign-in, the `http://10.0.2.2:8000` dev URL,
and made-up heart-rate values.

Regenerate all of them (emulator running, JDK 21 and `ANDROID_HOME` set):

    scripts/screenshots.sh

Produced by:
- **fixture**: `ScreenScreenshotsTest` (`watch/src/androidTest/.../screenshots/`) composes the screen with fixture
  state inside the app's `MaterialTheme` + `AppScaffold` and saves `captureToImage()`;
- **live**: `LiveScreenshotsTest` runs the app signed in with a fake token and the `TestPlans` day seeded in its
  database (no server is contacted for what is shown), and saves a `UiAutomation` screenshot.

| Image | Shows | Produced by |
|---|---|---|
| `sign-in.png` | Sign-in: "Sign in on phone" and "Use a code instead" | fixture |
| `sign-in-on-phone.png` | After "Sign in on phone": "Continue on your phone" | fixture |
| `sign-in-starting.png` | After "Use a code instead", while the code is requested: "Getting a code" | fixture |
| `sign-in-code.png` | After "Use a code instead": the dev verification URL and a made-up user code | fixture |
| `sign-in-code-end.png` | The code screen scrolled to its end: the last row, "Use a code instead", at rest | fixture |
| `sign-in-failed.png` | The code expired | fixture |
| `home-signed-out.png` | Home signed out: Sign in | fixture |
| `home-sign-in-again.png` | Home after the server refused the session: "wger needs you to sign in again" | fixture |
| `home-storage-not-ready.png` | Home while the Keystore is busy, with the two-tap Reset sign-in offered | fixture |
| `home-storage-busy.png` | Home while the Keystore is busy, without the reset offer | fixture |
| `home-today.png` | Home with today's plan: Push A, Bench press, Start | fixture |
| `home-today-stale.png` | Home with a plan that may have changed, and the heart-rate refusal footer | fixture |
| `home-today-end.png` | The same home with a notice, scrolled to its end: Sign out at rest | fixture |
| `home-uploads.png` | Home with the upload lines: "1 set waiting to upload" and "Can't reach the server" | fixture |
| `home-today-live.png` | The same home in the running app, from the seeded routine | live |
| `home-nothing-today.png` | Home with a plan but nothing to start today, with its notice | fixture |
| `home-rest-day.png` | Home on a rest day | fixture |
| `home-no-plan.png` | Home with no plan | fixture |
| `home-partly-unreadable.png` | Home when part of the plan could not be read | fixture |
| `home-done.png` | Home after today's session: Done | fixture |
| `tile-today.png` | The "wger today" tile in the tile carousel (added through the Wear debug surface) | live |
| `take-over.png` | Another app is recording: Continue without heart rate / Take over | fixture |
| `take-over-end.png` | The same question scrolled to its end | fixture |
| `set-face.png` | Exercise page, set 2 of 3 after one logged set: the `▲1` hint beside the time, the heart-rate line, the set, reps and weight, and Log | fixture |
| `set-face-long.png` | The same face with a 40-character exercise name and a weight of 1002.5 lb: one line each, Log still on the face | fixture |
| `set-face-hr-stale.png` | The set face with an old heart-rate reading: "♥ 112 · old" | fixture |
| `set-face-hr-off-wrist.png` | The set face with the watch off the wrist: "♥ not on wrist" | fixture |
| `set-face-hr-no-signal.png` | The set face when the sensor gives no signal: "♥ no signal" | fixture |
| `set-adjusters.png` | The page scrolled down: weight, reps and RIR adjusters, with the weight row selected for the crown | fixture |
| `set-scroll-bottom.png` | The page scrolled to its end: Finish workout | fixture |
| `finish-armed-open.png` | Finish workout tapped once with 2 sets not done: "2 not done · tap again" | fixture |
| `dots-partly-done.png` | A five-exercise day on its third page: the page dots show done, current and open exercises | fixture |
| `exercise-done.png` | A finished exercise: "Done", its set count and Add set | fixture |
| `rest.png` | Rest face: countdown from the plan (2:00), ring, heart rate, and the next set ("Next: set 3 / 3") | fixture |
| `rest-default.png` | Rest face with the default 90 s ("Rest (default)") and heart rate off | fixture |
| `rest-next-exercise.png` | Rest face after the last set of an exercise: the next exercise is named | fixture |
| `rest-long.png` | Rest face with a 40-character next exercise and a long set line ("100 × 10000 lb"), shortened to one line each | fixture |
| `timed.png` | Timed (cardio) screen: elapsed time, bpm, planned minutes, the plan's zone text | fixture |
| `timed-hr-off.png` | Timed screen with heart rate off | fixture |
| `done-sets.png` | The done sets above the face, scrolled to the top: `✓ Set N · values` rows, one of them 100 × 10000 lb; `▲3` beside the time | fixture |
| `done-sets-rest.png` | The done sets above the rest face | fixture |
| `done-sets-read-only.png` | Done sets with a read-only row (a set logged in kg, shown without a button) | fixture |
| `edit-set.png` | Edit set 1: weight, reps and RIR with − / + | fixture |
| `edit-set-end.png` | The edit screen scrolled to its end: Save | fixture |
| `edit-set-heavy.png` | The edit screen with 10000 lb, 100 reps and no RIR | fixture |
| `edit-set-kg.png` | The edit screen of a kg row, 102.5 kg, 12 reps, RIR 2 | fixture |
| `home-uploads-long.png` | Home with 12 sets waiting to upload and "Server not answering properly" | fixture |
| `finished-syncing.png` | Session saved while syncing, with the server-problem and "not accepted" lines | fixture |
| `timed-hr-stale.png` | Timed screen with an old heart-rate reading: "♥ 128 bpm · old" | fixture |
| `rest-face-hr-off-wrist.png` | Rest face with the watch off the wrist: "♥ not on wrist" | fixture |
| `all-sets-done.png` | The All sets done page: Finish workout | fixture |
| `finish-confirm.png` | The first Finish workout tap on the All sets done page: "Tap again to finish" | fixture |
| `finished.png` | Session saved | fixture |
| `finished-syncing-plain.png` | Session saved while uploads are still going: "Syncing…" | fixture |
| `finished-uploaded.png` | Session saved once everything is uploaded: "Everything uploaded ✓" | fixture |
| `finished-idle.png` | Session saved after the idle prompt ended it, with its note | fixture |
| `finished-end.png` | The same screen scrolled to its end: Close at rest | fixture |
| `still-training.png` | The in-app idle prompt: Still training? Continue / Finish | fixture |
| `still-training-end.png` | The idle prompt scrolled to its end: Finish at rest | fixture |
| `notification-still-training.png` | The idle prompt as a notification, opened from the notification list | live |
| `notification-still-training-actions.png` | The same notification scrolled to its Continue / Finish actions | live |
| `notification-upload.png` | The "Open wger to finish uploading" notification, opened from the notification list | live |
| `done-today.png` | Reopening a finished day: Done today | fixture |
| `session-ended.png` | Session ended because the wger account changed | fixture |
| `talk-test-idle.png` | Talk test, not started | fixture |
| `talk-test-idle-end.png` | Talk test with its idle-recording note, scrolled to it | fixture |
| `talk-test-recording.png` | Talk-test recording: stage clock, bpm, Stop | fixture |
| `talk-test-still.png` | The talk test's own idle question: Still recording? | fixture |
| `talk-test-stop.png` | After Stop: the chat's `talk_safety` text and Close | fixture |
| `talk-test-ended.png` | The recording ended | fixture |
