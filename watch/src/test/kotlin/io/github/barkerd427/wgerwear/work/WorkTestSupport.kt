package io.github.barkerd427.wgerwear.work

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Looper.getMainLooper
import androidx.work.Configuration
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.impl.model.WorkSpec
import java.util.concurrent.Executors
import java.util.concurrent.Future
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowNetworkCapabilities

/**
 * WorkManager calls `startWork` on the main looper, so every wait in these tests idles it between checks;
 * without that an enqueued job never starts. [awaitOnMain] idles, checks, sleeps 20 ms.
 */
internal fun awaitOnMain(boundMs: Long, what: String = "condition", condition: () -> Boolean) {
    val end = System.nanoTime() + boundMs * 1_000_000
    while (true) {
        shadowOf(getMainLooper()).idle()
        if (condition()) return
        if (System.nanoTime() > end) throw AssertionError("timed out after $boundMs ms waiting for $what")
        Thread.sleep(20)
    }
}

/** A wait that never idles the main looper, so no enqueued job starts meanwhile. */
internal fun awaitQuietly(boundMs: Long, what: String = "condition", condition: () -> Boolean) {
    val end = System.nanoTime() + boundMs * 1_000_000
    while (!condition()) {
        if (System.nanoTime() > end) throw AssertionError("timed out after $boundMs ms waiting for $what")
        Thread.sleep(20)
    }
}

/** The real WorkManager, initialized with a single-thread executor unless the startup provider already did. */
internal fun workManagerFor(context: Context): WorkManager {
    try {
        return WorkManager.getInstance(context)
    } catch (_: IllegalStateException) {
        // Without the default process name WorkManager takes Robolectric's process for a secondary one and the
        // greedy scheduler ignores every request, so no job would ever start.
        WorkManager.initialize(
            context,
            Configuration.Builder()
                .setExecutor(Executors.newSingleThreadExecutor())
                .setDefaultProcessName(Application.getProcessName())
                .build(),
        )
    }
    return WorkManager.getInstance(context)
}

/** `cancelAllWork`, then `pruneWork`, each awaited, so no test sees another's work. */
internal fun clearWork(wm: WorkManager) {
    val cancel = wm.cancelAllWork()
    awaitOnMain(5_000, "cancelAllWork") { cancel.result.isDone }
    val prune = wm.pruneWork()
    awaitOnMain(5_000, "pruneWork") { prune.result.isDone }
}

internal fun onceWork(wm: WorkManager, idle: Boolean = true): List<WorkInfo> {
    val f = wm.getWorkInfosForUniqueWork(SyncWorker.ONCE)
    if (idle) awaitOnMain(5_000, "work infos") { f.isDone } else awaitQuietly(5_000, "work infos") { f.isDone }
    return f.get()
}

/**
 * The stored spec of [info]. Room refuses main-thread queries, so it is read on another thread; Room is not on
 * the test compile classpath (work-runtime keeps it `implementation`), so the DAO is reached by reflection.
 */
internal fun specOf(context: Context, info: WorkInfo): WorkSpec {
    val pool = Executors.newSingleThreadExecutor()
    try {
        val f: Future<WorkSpec?> = pool.submit<WorkSpec?> {
            val wm = WorkManager.getInstance(context)
            val db = wm.javaClass.getMethod("getWorkDatabase").invoke(wm)
            val dao = db.javaClass.getMethod("workSpecDao").invoke(db)
            dao.javaClass.getMethod("getWorkSpec", String::class.java).invoke(dao, info.id.toString()) as WorkSpec?
        }
        return requireNotNull(f.get()) { "no stored spec for the work" }
    } finally {
        pool.shutdown()
    }
}

/**
 * Makes the active network a validated, internet-capable one, so jobs that need `NetworkType.CONNECTED` (every
 * production kick) can start. Robolectric reports it to nobody, though: WorkManager's network constraint waits
 * for a callback and gives up after 1 s, so [deliverNetwork] must be called while waiting.
 */
internal fun networkUp(context: Context) {
    val cm = context.getSystemService(ConnectivityManager::class.java)
    val caps = ShadowNetworkCapabilities.newInstance()
    shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    // NetworkRequest.Builder asks for this one by default (API 31+), and the shadow's capabilities lack it.
    shadowOf(caps).addCapability(NET_CAPABILITY_NOT_VCN_MANAGED)
    shadowOf(cm).setNetworkCapabilities(cm.activeNetwork, caps)
}

/** Reports the [networkUp] network to every callback registered so far (harmless when repeated). */
internal fun deliverNetwork(context: Context) {
    val cm = context.getSystemService(ConnectivityManager::class.java)
    val net = cm.activeNetwork ?: return
    val caps = cm.getNetworkCapabilities(net) ?: return
    shadowOf(cm).networkCallbacks.toList().forEach {
        it.onCapabilitiesChanged(net, caps)
        it.onBlockedStatusChanged(net, false) // the tracker waits for this too before it dispatches anything
    }
}

/** `NetworkCapabilities.NET_CAPABILITY_NOT_VCN_MANAGED` is hidden API; its value is 28. */
private const val NET_CAPABILITY_NOT_VCN_MANAGED = 28
