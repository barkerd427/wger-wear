package io.github.barkerd427.wgerwear.session

import android.content.Context
import android.os.PowerManager
import android.util.Log

/** A held wake lock; [release] is safe to call more than once. */
fun interface Held {
    fun release()
}

/** Takes partial wake locks; production's is [PowerWakeLocks], instrumented tests record theirs. */
fun interface WakeLocks {
    fun acquire(tag: String, timeoutMs: Long): Held
}

/** `PARTIAL_WAKE_LOCK`s, not reference counted, each with a timeout as a backstop. */
class PowerWakeLocks(context: Context) : WakeLocks {
    private val power = context.applicationContext.getSystemService(PowerManager::class.java)

    override fun acquire(tag: String, timeoutMs: Long): Held {
        val lock = power?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag) ?: return Held {
            Log.w(TAG, "no power service; $tag was not held")
        }
        lock.setReferenceCounted(false)
        lock.acquire(timeoutMs)
        return Held {
            if (lock.isHeld) {
                try {
                    lock.release()
                } catch (e: RuntimeException) {
                    // The timeout released it between isHeld and release().
                    Log.i(TAG, "$tag release: ${e.javaClass.simpleName}")
                }
            }
        }
    }

    private companion object {
        const val TAG = "wger-wear"
    }
}
