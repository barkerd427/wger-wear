package io.github.barkerd427.wgerwear.tile

import android.os.Looper
import androidx.wear.protolayout.LayoutElementBuilders
import com.google.common.util.concurrent.ListenableFuture
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.testing.TestTileClient
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * The tile service through `tiles-testing` (TestTileClient binds the real service on Robolectric):
 * the tile comes back with the 30 min freshness, the resources version and the model's texts.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class TileClientTest {
    class FixedTileService : TodayTileService() {
        override suspend fun currentModel(): TileModel = TileModel("Push A", "Bench press", TileButton.START)
    }

    private fun texts(e: LayoutElementBuilders.LayoutElement): List<String> = when (e) {
        is LayoutElementBuilders.Text -> listOf(e.text!!.value)
        is LayoutElementBuilders.Box -> e.contents.flatMap(::texts)
        is LayoutElementBuilders.Column -> e.contents.flatMap(::texts)
        else -> emptyList()
    }

    /** The client answers on the main looper, which Robolectric runs only when idled. */
    private fun <T> ListenableFuture<T>.await(): T {
        val deadline = System.currentTimeMillis() + 10_000
        while (!isDone && System.currentTimeMillis() < deadline) {
            shadowOf(Looper.getMainLooper()).idle()
            Thread.sleep(5)
        }
        return get(1, TimeUnit.SECONDS)
    }

    @Test
    fun serviceAnswersThroughTheTileClient() {
        val client = TestTileClient(FixedTileService(), Executor { it.run() })
        val tile = client.requestTile(RequestBuilders.TileRequest.Builder().build()).await()
        assertEquals(TILE_FRESHNESS.toMillis(), tile.freshnessIntervalMillis)
        assertEquals(TILE_RESOURCES_VERSION, tile.resourcesVersion)
        assertEquals(listOf("Push A", "Bench press", "Start"), texts(tile.tileTimeline!!.timelineEntries.single().layout!!.root!!))
        val res = client.requestTileResourcesAsync(RequestBuilders.ResourcesRequest.Builder().build()).await()
        assertEquals(TILE_RESOURCES_VERSION, res.version)
    }
}
