package com.anopticlabs.gravel.power

import android.content.Context
import android.os.PowerManager
import kotlin.time.Duration

/** [CpuWakeLock] as a partial wake lock named [tag], one per [holding] call. */
class AndroidCpuWakeLock(context: Context, private val tag: String) : CpuWakeLock {
    private val power = context.getSystemService(PowerManager::class.java)

    override suspend fun <T> holding(timeout: Duration, block: suspend () -> T): T {
        // Not reference counted: releasing a lock its timeout already released would otherwise throw.
        val lock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag).apply { setReferenceCounted(false) }
        lock.acquire(timeout.inWholeMilliseconds)
        try {
            return block()
        } finally {
            lock.release()
        }
    }
}
