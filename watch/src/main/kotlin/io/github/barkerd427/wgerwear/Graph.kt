package io.github.barkerd427.wgerwear

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import com.powersync.DatabaseDriverFactory
import com.powersync.PowerSyncDatabase
import io.github.barkerd427.wgerwear.auth.RemoteSignIn
import io.github.barkerd427.wgerwear.auth.SecureTokenStore
import io.github.barkerd427.wgerwear.core.auth.AuthState
import io.github.barkerd427.wgerwear.core.auth.Oidc
import io.github.barkerd427.wgerwear.core.auth.TokenManager
import io.github.barkerd427.wgerwear.core.auth.Tokens
import io.github.barkerd427.wgerwear.core.hr.HrDevice
import io.github.barkerd427.wgerwear.core.hr.HrSink
import io.github.barkerd427.wgerwear.core.model.STALE_AFTER
import io.github.barkerd427.wgerwear.core.model.planStale
import io.github.barkerd427.wgerwear.core.sync.AccountGate
import io.github.barkerd427.wgerwear.core.sync.BacklogReader
import io.github.barkerd427.wgerwear.core.sync.BacklogScope
import io.github.barkerd427.wgerwear.core.sync.ScopeWaiting
import io.github.barkerd427.wgerwear.core.sync.GymStore
import io.github.barkerd427.wgerwear.core.sync.RejectedUploads
import io.github.barkerd427.wgerwear.core.sync.RoutineCache
import io.github.barkerd427.wgerwear.core.sync.SyncHealth
import io.github.barkerd427.wgerwear.core.sync.TodayReader
import io.github.barkerd427.wgerwear.core.sync.TodayView
import io.github.barkerd427.wgerwear.core.sync.UploadBacklog
import io.github.barkerd427.wgerwear.core.sync.clearAccountData
import io.github.barkerd427.wgerwear.core.sync.connectWatch
import io.github.barkerd427.wgerwear.core.sync.WgerConnector
import io.github.barkerd427.wgerwear.core.sync.wgerWatchSchema
import io.github.barkerd427.wgerwear.core.time.ElapsedClock
import io.github.barkerd427.wgerwear.home.HomeSource
import io.github.barkerd427.wgerwear.home.HomeState
import io.github.barkerd427.wgerwear.home.HomeUi
import io.github.barkerd427.wgerwear.home.homeUi
import io.github.barkerd427.wgerwear.home.storageBusyState
import io.github.barkerd427.wgerwear.home.tickWhileBusy
import io.github.barkerd427.wgerwear.record.RecordHrController
import io.github.barkerd427.wgerwear.session.HealthServicesHrSource
import io.github.barkerd427.wgerwear.session.HrSource
import io.github.barkerd427.wgerwear.session.HOLD_STEP_LIMIT
import io.github.barkerd427.wgerwear.session.PowerWakeLocks
import io.github.barkerd427.wgerwear.session.SET_UPLOAD_LOCK
import io.github.barkerd427.wgerwear.session.UPLOAD_HOLD
import io.github.barkerd427.wgerwear.session.WakeLocks
import io.github.barkerd427.wgerwear.session.NoticeHooks
import io.github.barkerd427.wgerwear.session.SessionController
import io.github.barkerd427.wgerwear.session.isOver
import io.github.barkerd427.wgerwear.tile.TodayTileService
import io.github.barkerd427.wgerwear.work.KickFrom
import io.github.barkerd427.wgerwear.work.appOpenKick
import io.github.barkerd427.wgerwear.work.SyncKicker
import io.github.barkerd427.wgerwear.work.SyncWorker
import io.github.barkerd427.wgerwear.work.WorkManagerKicker
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import java.time.Clock
import java.time.Duration
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.sync.withLock

/**
 * The app's object graph, one per process (created by [App]). Every queue shares one [TokenManager]:
 * the PowerSync connector, the HR sink and the routine cache.
 */
class Graph(
    /** The application context (the hold stops the service with it). */
    val context: Context,
    val scope: CoroutineScope,
    /** Test seams: a separate token store and database so instrumented tests never touch the app's. */
    storeName: String = SecureTokenStore.DEFAULT_NAME,
    dbFilename: String = "wger-watch.db",
    /** Test seam: false keeps sessions from connecting PowerSync. */
    sessionConnect: Boolean = true,
    /** Test seam: replaces the runtime permission check of sessions. */
    sessionPermitted: ((String) -> Boolean)? = null,
    /** Test seam: an offset elapsed clock (idle tests); the app uses elapsedRealtime. */
    elapsedClock: ElapsedClock? = null,
    /** Test seam: replaces Health Services as the heart-rate source of sessions and the talk test. */
    hrSourceFactory: ((Context) -> HrSource)? = null,
    /** Test seam: the engine of the upload client ([connector] and [hrSink]); the app uses OkHttp. */
    httpEngine: HttpClientEngine? = null,
) : HomeSource {
    val clock: Clock = Clock.systemDefaultZone()
    /** Durations (rest timers, timed sessions, the reset offer) are measured on elapsedRealtime, never the wall clock. */
    val elapsed: ElapsedClock = elapsedClock ?: ElapsedClock { SystemClock.elapsedRealtime() }
    /** Read at every use (M3): a time-zone change while the process lives moves the local midnight with it. */
    val zone: ZoneId get() = ZoneId.systemDefault()
    private val zoneOf: () -> ZoneId = { ZoneId.systemDefault() }
    val baseUrl: String = BuildConfig.WGER_BASE_URL

    val http = HttpClient(OkHttp) {
        install(HttpTimeout) {
            connectTimeoutMillis = 15_000
            requestTimeoutMillis = 30_000
        }
    }

    /** The client both upload queues use: [http] unless a test hands in its own engine. */
    private val uploadHttp: HttpClient = httpEngine?.let { HttpClient(it) } ?: http

    val db: PowerSyncDatabase = PowerSyncDatabase(
        factory = DatabaseDriverFactory(context),
        schema = wgerWatchSchema,
        dbFilename = dbFilename,
    )

    val oidc = Oidc(http, baseUrl, BuildConfig.WGER_CLIENT_ID, clock)
    val tokenManager = TokenManager(oidc, SecureTokenStore.create(context, scope, storeName), clock, scope, elapsed = elapsed) // create() never throws
    val remoteSignIn = RemoteSignIn(oidc)

    /** Why each upload queue last failed (`kv`), and the uploads the server refused (parked, never retried). */
    val syncHealth = SyncHealth(db, clock)
    val rejectedUploads = RejectedUploads(db, clock)

    val connector = WgerConnector(uploadHttp, baseUrl, tokens = tokenManager, health = syncHealth, onRejected = rejectedUploads::park)

    /** F6: the production HR gate decides whether anything is ever sent. */
    val hrSink = HrSink(
        db, uploadHttp, baseUrl,
        tokens = tokenManager,
        clock = clock,
        enabled = BuildConfig.HR_SINK_ALLOWED,
        device = HrDevice(vendor = Build.MANUFACTURER, model = Build.MODEL, app = "wger-wear/${BuildConfig.VERSION_NAME}"),
        health = syncHealth,
    )

    /** What waits to upload and why (the backlog read model). */
    val backlog = BacklogReader(db, hrSink, syncHealth, rejectedUploads, clock)

    /** Every request for an upload goes through this; only tests replace it (with a recording one). */
    @Volatile var kicker: SyncKicker = WorkManagerKicker(context)

    /** Kicks [from] when something is pending; true when it did. */
    suspend fun kickIfPending(from: KickFrom): Boolean = SyncWorker.kickIfPending(backlog.read(), kicker, from)

    /** Elapsed time of the last stale-plan kick in this process; null before the first. */
    @Volatile var lastStaleKickMs: Long? = null

    /**
     * The app comes forward. Pending rows kick [KickFrom.APP_OPEN] at once. Otherwise, once the token store
     * is read (bounded wait), a stale plan outside a workout kicks [KickFrom.PLAN_STALE], at most once per
     * [STALE_AFTER] per process. True when it kicked.
     */
    suspend fun kickOnAppOpen(): Boolean {
        if (kickIfPending(KickFrom.APP_OPEN)) return true
        val tokensReady = withTimeoutOrNull(5_000) { tokenManager.ready.first { it } } == true
        val from = try {
            val stale = todayReader.read().today.planStale()
            val workoutOpen = sessions.live()
            val last = lastStaleKickMs
            appOpenKick(
                pending = false, planStale = stale, workoutOpen = workoutOpen,
                signedIn = tokensReady && signedIn,
                sinceLastStaleKickMs = last?.let { elapsed.elapsedMs() - it },
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.i("wger-wear", "stale plan check failed: ${e.javaClass.simpleName}")
            null
        } ?: return false
        kicker.kick(from)
        if (from == KickFrom.PLAN_STALE) lastStaleKickMs = elapsed.elapsedMs()
        return true
    }

    /** Connects PowerSync for the watch's streams; used by the session and the worker. A settable test seam. */
    @Volatile var connectSync: suspend () -> Unit = { connectWatch(db, connector) }

    /** Partial wake locks (the hold, the set upload). Test seam: production never sets it. */
    @Volatile var wakeLocks: WakeLocks = PowerWakeLocks(context)

    /** How long a hold keeps the service after Finish or Stop; read once at Finish. Test seam. */
    @Volatile var uploadHold: Duration = UPLOAD_HOLD

    /** The bound of the wake lock after each logged set. Test seam. */
    @Volatile var setUploadLock: Duration = SET_UPLOAD_LOCK

    /** The bound of each end step of a hold (release, kick, stop) and of its backlog read. Test seam. */
    @Volatile var holdStepLimit: Duration = HOLD_STEP_LIMIT

    /** What a hold still waits for; the hold reads it only through this. Test seam. */
    @Volatile var scopeWaiting: suspend (BacklogScope) -> ScopeWaiting = { backlog.waiting(it) }

    val routineCache = RoutineCache(http, baseUrl, tokenManager, db, clock)
    val gymStore = GymStore(db, clock, zoneOf)
    val todayReader = TodayReader(db, routineCache, clock, zoneOf)

    /** Session writes vs account switches (see [AccountGate]); switches also hold [syncLock]. */
    val accountGate = AccountGate()

    /** The workout session (Task 9). */
    val sessions = SessionController(
        context, this,
        hrSourceFactory = hrSourceFactory ?: ::HealthServicesHrSource,
        granted = sessionPermitted ?: SessionController.permissionCheck(context),
        connect = sessionConnect,
    )

    /** The talk-test recording (Task 10); never live together with a session. */
    val recorder = RecordHrController(
        context, this,
        hrSourceFactory = hrSourceFactory ?: ::HealthServicesHrSource,
        granted = sessionPermitted ?: SessionController.permissionCheck(context),
    )

    init {
        // SessionController.reconcile must never end the recording's exercise.
        sessions.otherLive = { recorder.live() }
    }

    /** True while a hold keeps the service after a Finish or a recording's Stop. */
    val holding: StateFlow<Boolean> = combine(sessions.finish.map { it?.holding == true }, recorder.holding) { a, b -> a || b }
        .stateIn(scope, SharingStarted.Eagerly, false)

    /** True while a session or a recording is running. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val active: StateFlow<Boolean> = combine(
        sessions.active.flatMapLatest { a -> if (a == null) flowOf(false) else a.vm.state.map { !it.isOver() } },
        recorder.active.flatMapLatest { a -> if (a == null) flowOf(false) else a.vm.state.map { a.vm.isLive() } },
    ) { a, b -> a || b }.stateIn(scope, SharingStarted.Eagerly, false)

    /** What the controllers tell the upload notice (arm at Finish or Stop, disarm at a start). The graph holds no presence. */
    @Volatile var noticeHooks: NoticeHooks = NoticeHooks.NONE

    /**
     * Asks the system for a new tile (Task 10). Called after every sync run, every account change
     * ([signedIn], [signOut], [resetSignIn]) and every auth state change (App), so the tile never keeps
     * showing a previous account's plan. Replaceable by tests.
     */
    @Volatile var requestTileUpdate: () -> Unit = { TodayTileService.requestUpdate(context) }

    override val home: Flow<HomeUi> = combine(
        tokenManager.state,
        tokenManager.ready,
        tokenManager.storage.tickWhileBusy(), // re-evaluates the reset offer's time rule while busy
        todayReader.watch().map<TodayView, TodayView?> { it }.onStart { emit(null) },
        backlog.watch().onStart { emit(UploadBacklog.EMPTY) },
    ) { auth, ready, storage, view, waiting ->
        when {
            ready -> homeUi(auth, view, waiting.hrRefused.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), hrSink.enabled, waiting)
            storage.busy -> HomeUi(storageBusyState(storage, elapsed.elapsedMs()), null)
            else -> HomeUi(HomeState.Loading, null)
        }
    }

    /**
     * Held by every [SyncWorker] run, by every account switch ([signedIn], [signOut], [resetSignIn]) and
     * by the session's HR upload (`SessionHr.record`), so an account switch never interleaves with a
     * run or upload that already read the previous account's rows. Session writes go through
     * [accountGate] instead (a short lock, so logging a set never waits for a sync run).
     */
    val syncLock = Mutex()

    /**
     * Stores a completed sign-in, which un-pauses every queue, and syncs at once. A different wger
     * account (or an unknown previous one) first gets the watch cleared ([clearAccountData]) so the
     * previous account's unsent sessions, logs, stop sessions and HR rows never upload under it.
     */
    suspend fun signedIn(tokens: Tokens) {
        // M2: the account's subject is resolved (userinfo, HTTP) before any lock, so a running session's
        // set and HR writes never wait on the network.
        val withSubject = if (tokens.subject != null) tokens else tokens.copy(subject = oidc.subject(tokens.access))
        syncLock.withLock {
            accountGate.switching { endSessions ->
                // Only a different account ends a running session (its later writes are dropped) and clears.
                tokenManager.signIn(withSubject) {
                    endSessions()
                    clearAccountData(db)
                }
            }
        }
        requestTileUpdate()
        kicker.kick(KickFrom.USER)
    }

    /**
     * The user-confirmed "Reset sign-in" for a token store that stays unreadable: clears the local
     * database (unsent data included; the user was told) and resets the store (keyset, token file,
     * Keystore alias). Throws if the storage is still unusable afterwards.
     */
    suspend fun resetSignIn() {
        syncLock.withLock {
            accountGate.switching { endSessions ->
                endSessions()
                clearAccountData(db)
                tokenManager.resetStorage()
            }
        }
        requestTileUpdate()
    }

    /** Revokes the grant, forgets the tokens and clears the local database (unsent data included). */
    suspend fun signOut() {
        syncLock.withLock {
            accountGate.switching { endSessions ->
                tokenManager.signOut()
                // A running session ends before the clear; none of its writes can land afterwards.
                endSessions()
                clearAccountData(db)
            }
        }
        requestTileUpdate()
    }

    val signedIn: Boolean get() = tokenManager.state.value == AuthState.SignedIn
}
