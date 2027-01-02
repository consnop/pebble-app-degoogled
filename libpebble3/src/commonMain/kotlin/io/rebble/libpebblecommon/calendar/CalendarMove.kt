package io.rebble.libpebblecommon.calendar

import io.rebble.libpebblecommon.packets.blobdb.TimelineAttribute
import io.rebble.libpebblecommon.packets.blobdb.TimelineItem
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

/** The new start the user picked on the watch: the Timestamp attribute, in little-endian seconds. */
internal fun List<TimelineItem.Attribute>.pickedStart(): Instant? {
    val content = firstOrNull { it.attributeId.get() == TimelineAttribute.Timestamp.id }?.content?.get()
    if (content == null || content.size != 4) return null
    val seconds = content.foldIndexed(0L) { i, sum, byte -> sum or (byte.toLong() shl (8 * i)) }
    return Instant.fromEpochSeconds(seconds)
}

/** The start to store for it: all-day events start at midnight UTC of their (local) date. */
internal fun Instant.asEventStart(allDay: Boolean, timeZone: TimeZone): Instant =
    if (allDay) toLocalDateTime(timeZone).date.atStartOfDayIn(TimeZone.UTC) else this
