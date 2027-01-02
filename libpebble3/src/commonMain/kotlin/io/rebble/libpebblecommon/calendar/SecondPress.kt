package io.rebble.libpebblecommon.calendar

import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlin.uuid.Uuid

/** Tells the press that confirms an action on a pin from the first one, which only asks for it. */
internal class SecondPress(private val timeSource: TimeSource = TimeSource.Monotonic) {
    private var first: Pair<Uuid, TimeMark>? = null

    fun isSecond(itemId: Uuid): Boolean {
        val confirmed = first?.let { (id, until) -> id == itemId && until.hasNotPassedNow() } ?: false
        first = if (confirmed) null else itemId to (timeSource.markNow() + TIMEOUT)
        return confirmed
    }

    private companion object {
        val TIMEOUT = 30.seconds
    }
}
