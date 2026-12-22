package io.github.barkerd427.wgerwear.core.sync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Keeps an account switch from interleaving with session writes (binding item from the Task 8
 * reviews: no HR or log from account A may be written after account B signs in).
 *
 * A session remembers [epoch] when it starts and makes every local write (session, set log, stop
 * session, `hr_buffer` row) through [ifCurrent]. A sign-in that changes the account, a sign-out and a
 * storage reset run their clear inside [switching] and call `endSessions()` first, which moves
 * [epoch] on. Writes and the switch hold the same short lock, so a write either lands before the
 * clear (and is cleared with the rest) or sees the new epoch and is dropped; it can never land after.
 * Sessions watch [epoch] and end themselves.
 *
 * HR uploads ([io.github.barkerd427.wgerwear.core.hr.HrSink.record]) send rows with the current token,
 * so they also run under the app's sync lock (the one every switch holds) after checking [epoch].
 */
class AccountGate {
    private val lock = Mutex()
    private val _epoch = MutableStateFlow(0L)
    val epoch: StateFlow<Long> = _epoch.asStateFlow()

    /** Runs [block] under the gate only while the account is still the one of [epoch]; else null. */
    suspend fun <T> ifCurrent(epoch: Long, block: suspend () -> T): T? = lock.withLock {
        if (_epoch.value != epoch) null else block()
    }

    /**
     * Runs an account change under the gate. [block] calls `endSessions()` once it knows the account
     * really changes (before clearing anything); a same-account sign-in never calls it and running
     * sessions continue.
     */
    suspend fun <T> switching(block: suspend (endSessions: () -> Unit) -> T): T = lock.withLock {
        block { _epoch.value = _epoch.value + 1 }
    }
}
