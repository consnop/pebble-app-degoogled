package com.anopticlabs.gravel.power

import kotlin.time.Duration

/**
 * Keeps the phone's CPU running through work the watch is waiting on. With the screen off,
 * Android suspends the CPU as soon as nothing holds it awake, and a suspended phone makes no
 * progress on a network request while the watch's own clock keeps running.
 */
interface CpuWakeLock {
    /** Runs [block] with the CPU held awake until it returns, or for at most [timeout]. */
    suspend fun <T> holding(timeout: Duration, block: suspend () -> T): T

    /** Holds nothing: for platforms without CPU suspend, and tests. */
    object None : CpuWakeLock {
        override suspend fun <T> holding(timeout: Duration, block: suspend () -> T): T = block()
    }
}
