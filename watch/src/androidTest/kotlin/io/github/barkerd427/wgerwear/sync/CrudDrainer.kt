package io.github.barkerd427.wgerwear.sync

import android.os.SystemClock
import io.github.barkerd427.wgerwear.Graph
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Stands in for the session's PowerSync connection (tests build the graph with `sessionConnect = false`,
 * which opens none): every 200 ms, while a CRUD transaction waits, `g.connector.uploadData(g.db)`,
 * counting what it throws. A test that does not start one leaves its CRUD rows queued on purpose.
 */
class CrudDrainer(private val g: Graph) {
    /** Uploads that threw (a 503, a network error, ...). */
    val throws = AtomicInteger()

    /** Elapsed realtime when an upload last left the queue empty; 0 until then. */
    @Volatile var drainedAtMs = 0L
        private set

    private var job: Job? = null

    fun start(scope: CoroutineScope): CrudDrainer {
        job = scope.launch {
            while (isActive) {
                try {
                    if (g.db.getNextCrudTransaction() != null) {
                        g.connector.uploadData(g.db)
                        if (g.db.getNextCrudTransaction() == null) drainedAtMs = SystemClock.elapsedRealtime()
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    throws.incrementAndGet()
                }
                delay(200)
            }
        }
        return this
    }

    suspend fun stop() {
        job?.cancelAndJoin()
    }
}
