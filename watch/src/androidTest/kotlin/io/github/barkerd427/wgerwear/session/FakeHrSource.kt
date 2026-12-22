package io.github.barkerd427.wgerwear.session

import io.github.barkerd427.wgerwear.core.hr.HrSample
import io.github.barkerd427.wgerwear.core.model.ExerciseKind
import io.github.barkerd427.wgerwear.core.session.HrAvailability
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow

/**
 * A Health Services stand-in. Like the real source, [stop] delivers the exercise's final batch
 * ([finalSample], the ended update's data) before the sample flow completes.
 */
class FakeHrSource : HrSource {
    private val ch = Channel<HrSample>(Channel.UNLIMITED)
    override val samples: Flow<HrSample> = ch.receiveAsFlow()
    override val systemEnded = MutableSharedFlow<Unit>()
    override val availability = MutableStateFlow(HrAvailability.AVAILABLE)

    @Volatile var finalSample: HrSample? = null
    @Volatile var failStart = false
    @Volatile var started: ExerciseKind? = null

    /** W-6: `stop()` never returns (a Health Services binder future that never completes). */
    @Volatile var hangStop = false

    fun emit(s: HrSample) {
        ch.trySend(s)
    }

    override suspend fun start(kind: ExerciseKind) {
        if (failStart) throw IllegalStateException("Health Services unavailable")
        started = kind
    }

    override suspend fun stop() {
        if (hangStop) awaitCancellation()
        finalSample?.let { ch.send(it) }
        ch.close()
    }
}
