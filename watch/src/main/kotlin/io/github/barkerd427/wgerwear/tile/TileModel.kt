package io.github.barkerd427.wgerwear.tile

import androidx.wear.protolayout.ActionBuilders
import androidx.wear.protolayout.ColorBuilders.argb
import androidx.wear.protolayout.DimensionBuilders.dp
import androidx.wear.protolayout.DimensionBuilders.expand
import androidx.wear.protolayout.DimensionBuilders.sp
import androidx.wear.protolayout.DimensionBuilders.wrap
import androidx.wear.protolayout.LayoutElementBuilders
import androidx.wear.protolayout.ModifiersBuilders
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.tiles.TileBuilders
import io.github.barkerd427.wgerwear.BuildConfig
import io.github.barkerd427.wgerwear.core.model.Today
import java.time.Duration
import java.time.Instant

/** What the tile's one button does. Neither starts anything by itself: both open the app. */
enum class TileButton(val label: String) {
    /** Opens the app with [EXTRA_START_TODAY]: the same start as the home screen's Start. */
    START("Start"),

    /** Opens the app. */
    OPEN("Open"),
}

/** The tile: today's plan summary only (title, optional subtitle, optional button). */
data class TileModel(val title: String, val subtitle: String?, val button: TileButton?)

const val EXTRA_START_TODAY = "start_today"
const val MAY_HAVE_CHANGED = "may have changed"

/** The tile asks the system to request it again after this long. */
val TILE_FRESHNESS: Duration = Duration.ofMinutes(30)

/** A tile request with a routine cache older than this enqueues the one-shot sync. */
val ROUTINE_REFRESH_AFTER: Duration = Duration.ofHours(1)

/**
 * The tile for today (Task 10 table): a workout shows its label, the first exercise (else "N
 * exercises", plus "may have changed" when stale) and START; a rest day has no button; a done day
 * shows the label with a tick and OPEN; no plan and signed out show OPEN. Signed out shows nothing of
 * any plan. [firstExercise] is the cached name of the first exercise (the home screen's), when known.
 */
fun tileModel(today: Today, done: Boolean, signedIn: Boolean, firstExercise: String? = null): TileModel {
    if (!signedIn) return TileModel("Sign in", null, TileButton.OPEN)
    return when (today) {
        is Today.Workout -> {
            val label = today.day.label.ifBlank { "Workout" }
            if (done) {
                TileModel("$label ✓", null, TileButton.OPEN)
            } else {
                val n = today.day.entries.size
                val base = firstExercise?.takeIf { it.isNotBlank() } ?: if (n == 1) "1 exercise" else "$n exercises"
                TileModel(label, if (today.stale) "$base · $MAY_HAVE_CHANGED" else base, TileButton.START)
            }
        }
        is Today.Rest -> TileModel("Rest day", null, null)
        is Today.NoPlan -> TileModel("No plan", null, TileButton.OPEN)
    }
}

/**
 * Whether an activity launch is the tile's START: the extra is set, the launch is fresh (not an
 * activity restored after recreation) and not a relaunch from the recents list, which replays the
 * original intent. Anything else never starts a session.
 */
fun startTodayRequested(startToday: Boolean, flags: Int, restored: Boolean): Boolean =
    startToday && !restored && (flags and android.content.Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) == 0

/** Fix M5: a tile request enqueues the one-shot sync at most this often. */
val TILE_SYNC_MIN_INTERVAL: Duration = Duration.ofMinutes(15)

/**
 * Whether a tile request enqueues the one-shot sync: an upload is [pending] (every view, whatever the plan's
 * age), or the routine cache needs a refresh ([needsRoutineRefresh]) and the last enqueue was at least
 * [TILE_SYNC_MIN_INTERVAL] ago (an enqueue "in the future", after the clock was set back, never blocks it).
 */
fun shouldEnqueueTileSync(fetchedAt: Instant?, lastEnqueuedAt: Instant?, now: Instant, pending: Boolean = false): Boolean {
    if (pending) return true
    if (!needsRoutineRefresh(fetchedAt, now)) return false
    if (lastEnqueuedAt == null || lastEnqueuedAt.isAfter(now)) return true
    return Duration.between(lastEnqueuedAt, now) >= TILE_SYNC_MIN_INTERVAL
}

/** True when the routine cache is missing or older than [ROUTINE_REFRESH_AFTER]. */
fun needsRoutineRefresh(fetchedAt: Instant?, now: Instant): Boolean =
    fetchedAt == null || Duration.between(fetchedAt, now) > ROUTINE_REFRESH_AFTER

const val TILE_RESOURCES_VERSION = "1"
private const val MAIN_ACTIVITY = "io.github.barkerd427.wgerwear.MainActivity"

private fun text(s: String, sizeSp: Float, color: Int, maxLines: Int = 2): LayoutElementBuilders.Text =
    LayoutElementBuilders.Text.Builder()
        .setText(s)
        .setMaxLines(maxLines)
        .setMultilineAlignment(LayoutElementBuilders.TEXT_ALIGN_CENTER)
        .setFontStyle(LayoutElementBuilders.FontStyle.Builder().setSize(sp(sizeSp)).setColor(argb(color)).build())
        .build()

private fun launch(start: Boolean): ActionBuilders.LaunchAction {
    val activity = ActionBuilders.AndroidActivity.Builder()
        .setPackageName(BuildConfig.APPLICATION_ID)
        .setClassName(MAIN_ACTIVITY)
    if (start) activity.addKeyToExtraMapping(EXTRA_START_TODAY, ActionBuilders.booleanExtra(true))
    return ActionBuilders.LaunchAction.Builder().setAndroidActivity(activity.build()).build()
}

/** The tile's layout: title, subtitle and a pill button whose only action is opening the app. */
fun tileLayout(model: TileModel): LayoutElementBuilders.Layout {
    val column = LayoutElementBuilders.Column.Builder()
        .setWidth(expand())
        .setHorizontalAlignment(LayoutElementBuilders.HORIZONTAL_ALIGN_CENTER)
        .addContent(text(model.title, 18f, 0xFFFFFFFF.toInt()))
    model.subtitle?.let {
        column.addContent(LayoutElementBuilders.Spacer.Builder().setHeight(dp(4f)).build())
        column.addContent(text(it, 14f, 0xFFBDC1C6.toInt()))
    }
    model.button?.let { b ->
        column.addContent(LayoutElementBuilders.Spacer.Builder().setHeight(dp(10f)).build())
        column.addContent(
            LayoutElementBuilders.Box.Builder()
                .setWidth(wrap())
                .setHeight(dp(44f))
                .setModifiers(
                    ModifiersBuilders.Modifiers.Builder()
                        .setClickable(
                            ModifiersBuilders.Clickable.Builder()
                                .setId(b.name)
                                .setOnClick(launch(start = b == TileButton.START))
                                .build(),
                        )
                        .setBackground(
                            ModifiersBuilders.Background.Builder()
                                .setColor(argb(0xFFAECBFA.toInt()))
                                .setCorner(ModifiersBuilders.Corner.Builder().setRadius(dp(22f)).build())
                                .build(),
                        )
                        .setPadding(ModifiersBuilders.Padding.Builder().setStart(dp(20f)).setEnd(dp(20f)).build())
                        .build(),
                )
                .addContent(text(b.label, 15f, 0xFF062E6F.toInt(), maxLines = 1))
                .build(),
        )
    }
    val root = LayoutElementBuilders.Box.Builder()
        .setWidth(expand())
        .setHeight(expand())
        .setModifiers(ModifiersBuilders.Modifiers.Builder().setPadding(ModifiersBuilders.Padding.Builder().setAll(dp(16f)).build()).build())
        .addContent(column.build())
        .build()
    return LayoutElementBuilders.Layout.Builder().setRoot(root).build()
}

/** The whole tile for [model], refreshed every [TILE_FRESHNESS]. */
fun tileFor(model: TileModel): TileBuilders.Tile = TileBuilders.Tile.Builder()
    .setResourcesVersion(TILE_RESOURCES_VERSION)
    .setFreshnessIntervalMillis(TILE_FRESHNESS.toMillis())
    .setTileTimeline(TimelineBuilders.Timeline.fromLayoutElement(tileLayout(model).root!!))
    .build()
