package io.github.barkerd427.wgerwear.tile

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.wear.protolayout.DeviceParametersBuilders
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.renderer.TileRenderer
import io.github.barkerd427.wgerwear.Graph
import io.github.barkerd427.wgerwear.core.auth.Oidc
import io.github.barkerd427.wgerwear.core.auth.Tokens
import io.github.barkerd427.wgerwear.core.sync.clearAccountData
import io.github.barkerd427.wgerwear.session.seedStrengthToday
import java.time.Instant
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The tile on the device: the service's own request handling (`onTileRequest` /
 * `onTileResourcesRequest`) inflated by the platform ProtoLayout renderer (`tiles-renderer`), and the
 * tile's account rules against a real [Graph]: signed out it shows nothing of a plan; after a sign-out
 * it is "Sign in" again. (`tiles-testing`'s TestTileClient needs Robolectric, so it runs in the JVM
 * test `TileClientTest`.)
 */
@RunWith(AndroidJUnit4::class)
class TileSmokeTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val direct = Executor { it.run() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val dbName = "tile-smoke-test.db"
    private var g: Graph? = null

    @After
    fun tearDown() {
        g?.let { runBlocking { clearAccountData(it.db); it.db.close() } }
        scope.cancel()
        context.deleteDatabase(dbName)
    }

    /** The real service's request path with a fixed model (its Graph lookup replaced). */
    class FixedTileService(private val model: TileModel) : TodayTileService() {
        override suspend fun currentModel(): TileModel = model
        fun tile(r: RequestBuilders.TileRequest) = onTileRequest(r)
        fun resources(r: RequestBuilders.ResourcesRequest) = onTileResourcesRequest(r)
    }

    private fun request(): RequestBuilders.TileRequest = RequestBuilders.TileRequest.Builder()
        .setDeviceConfiguration(
            DeviceParametersBuilders.DeviceParameters.Builder()
                .setScreenWidthDp(192).setScreenHeightDp(192).setScreenDensity(2f)
                .setScreenShape(DeviceParametersBuilders.SCREEN_SHAPE_ROUND)
                .setDevicePlatform(DeviceParametersBuilders.DEVICE_PLATFORM_WEAR_OS)
                .build(),
        )
        .build()

    private fun allTexts(v: View): List<String> = when (v) {
        is TextView -> listOf(v.text.toString())
        is ViewGroup -> (0 until v.childCount).flatMap { allTexts(v.getChildAt(it)) }
        else -> emptyList()
    }

    /** Requests the tile from the service and inflates it with the platform renderer; returns the texts shown. */
    private fun render(model: TileModel): List<String> {
        val service = FixedTileService(model)
        val tile = service.tile(request()).get(10, TimeUnit.SECONDS)
        assertEquals(TILE_FRESHNESS.toMillis(), tile.freshnessIntervalMillis)
        val res = service.resources(
            RequestBuilders.ResourcesRequest.Builder().setVersion(tile.resourcesVersion).build(),
        ).get(10, TimeUnit.SECONDS)
        val layout = tile.tileTimeline!!.timelineEntries.single().layout!!
        // The test APK's context: tiles-renderer (an androidTest dependency) keeps its theme resources there.
        val ctx = InstrumentationRegistry.getInstrumentation().context
        var texts: List<String> = emptyList()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val parent = FrameLayout(ctx)
            val renderer = TileRenderer(ctx, direct) {}
            renderer.inflateAsync(layout, res ?: ResourceBuilders.Resources.Builder().build(), parent).get(10, TimeUnit.SECONDS)
            texts = allTexts(parent)
        }
        return texts
    }

    @Test
    fun rendersEveryState() {
        assertEquals(listOf("Push A", "Bench press", "Start"), render(TileModel("Push A", "Bench press", TileButton.START)))
        assertEquals(listOf("Rest day"), render(TileModel("Rest day", null, null)))
        assertEquals(listOf("Push A ✓", "Open"), render(TileModel("Push A ✓", null, TileButton.OPEN)))
        assertEquals(listOf("No plan", "Open"), render(TileModel("No plan", null, TileButton.OPEN)))
        assertEquals(listOf("Sign in", "Open"), render(TileModel("Sign in", null, TileButton.OPEN)))
    }

    @Test
    fun tileFollowsTheAccount() = runBlocking<Unit> {
        context.deleteDatabase(dbName)
        val graph = Graph(context, scope, storeName = "tile-smoke-test-tokens", dbFilename = dbName, sessionConnect = false)
        g = graph
        graph.tokenManager.load()
        runCatching { graph.signOut() }
        seedStrengthToday(graph)
        assertEquals("signed out: nothing of the plan", TileModel("Sign in", null, TileButton.OPEN), TodayTileService.modelFor(graph))

        graph.tokenManager.signIn(Tokens("at", "rt", Instant.now().plusSeconds(3000), Oidc.SCOPES, subject = "tile-a")) {}
        assertEquals(TileModel("Push A", "Bench press", TileButton.START), TodayTileService.modelFor(graph))

        var updates = 0
        graph.requestTileUpdate = { updates++ }
        graph.signOut()
        assertTrue("an account change asks the tile to refresh", updates >= 1)
        assertEquals(TileModel("Sign in", null, TileButton.OPEN), TodayTileService.modelFor(graph))
        assertEquals("the plan is gone from the watch", 0L, graph.db.get("SELECT count(*) FROM routine_cache") { it.getLong(0)!! })
    }
}
