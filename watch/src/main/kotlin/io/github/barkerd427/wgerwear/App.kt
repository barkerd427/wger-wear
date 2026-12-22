package io.github.barkerd427.wgerwear

import android.app.Application
import io.github.barkerd427.wgerwear.session.UploadNotice
import io.github.barkerd427.wgerwear.session.noticeInputs
import io.github.barkerd427.wgerwear.work.KickFrom
import io.github.barkerd427.wgerwear.work.SyncWorker
import android.util.Log
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import java.io.IOException

class App : Application() {
    /** Background failures are logged by class name only (never a token) and never kill the process. */
    val appScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, e -> Log.w("wger-wear", "background task failed: ${e.javaClass.simpleName}") },
    )

    /** Built on first use; `onCreate` touches it (the upload notice wiring), so every process start builds it, on the main thread. */
    val graph: Graph by lazy { Graph(this, appScope) }

    /** Where the person is in the app, and the upload notice that follows it (Task 7); set in [onCreate]. */
    lateinit var presence: PresenceTracker
        private set
    lateinit var uploadNotice: UploadNotice
        private set

    override fun onCreate() {
        super.onCreate()
        presence = PresenceTracker(this, appScope).also { it.register(this) }
        uploadNotice = UploadNotice(this, noticeInputs(graph, presence.state))
        graph.noticeHooks = uploadNotice
        appScope.launch { uploadNotice.watch() }
        appScope.launch {
            // A busy Keystore (e.g. right after boot) is retried; the home screen shows Loading meanwhile.
            var wait = 2_000L
            while (true) {
                try {
                    graph.tokenManager.load()
                    break
                } catch (e: IOException) {
                    delay(wait)
                    wait = (wait * 2).coerceAtMost(60_000L)
                }
            }
            // Whatever a previous run left behind goes out now (a worker-started process keeps its backoff).
            graph.kickIfPending(KickFrom.APP_START)
        }
        // Task 10: any auth change (sign-in, sign-out, a refused token) refreshes the tile at once.
        appScope.launch { graph.tokenManager.state.drop(1).collect { graph.requestTileUpdate() } }
        // Fix I2: an exercise of ours left running by a crash or kill is ended (no session is live yet).
        appScope.launch { graph.sessions.reconcile() }
        SyncWorker.schedule(this)
    }
}
