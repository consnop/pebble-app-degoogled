package io.rebble.libpebblecommon.calendar

import io.rebble.libpebblecommon.database.entity.BaseAction
import io.rebble.libpebblecommon.database.entity.TimelinePin
import io.rebble.libpebblecommon.packets.blobdb.TimelineItem
import io.rebble.libpebblecommon.services.blobdb.TimelineActionResult

interface PlatformCalendarActionHandler {
    /** @param attributes what the watch sent along, such as the new time of a moved event */
    suspend operator fun invoke(
        pin: TimelinePin,
        action: BaseAction,
        attributes: List<TimelineItem.Attribute>,
    ): TimelineActionResult

    /** The answer to a [io.rebble.libpebblecommon.services.blobdb.TimelineActionQuestion] about the pin. */
    suspend fun choose(pin: TimelinePin, actionId: UByte): TimelineActionResult
}
