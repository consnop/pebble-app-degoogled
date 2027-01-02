package io.rebble.libpebblecommon.calendar

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.provider.CalendarContract
import co.touchlab.kermit.Logger
import io.rebble.libpebblecommon.database.entity.BaseAction
import io.rebble.libpebblecommon.database.entity.TimelinePin
import io.rebble.libpebblecommon.packets.blobdb.TimelineIcon
import io.rebble.libpebblecommon.packets.blobdb.TimelineItem
import io.rebble.libpebblecommon.services.blobdb.TimelineActionResult
import kotlinx.datetime.TimeZone

class AndroidCalendarActionHandler(
    private val contentResolver: ContentResolver,
) : PlatformCalendarActionHandler {
    private val logger = Logger.withTag("AndroidCalendarActionHandler")
    private val deletePress = SecondPress()

    override suspend fun invoke(
        pin: TimelinePin,
        action: BaseAction,
        attributes: List<TimelineItem.Attribute>,
    ): TimelineActionResult {
        val internalType = action.internalType
            ?: return failed("No internal type on calendar action ${action.actionID}")
        val backing = pin.backingId?.let { parseBackingId(it) }
            ?: return failed("No backing id on pin ${pin.itemId}")

        return when (internalType) {
            CalendarPinInternalType.ACCEPT -> rsvp(backing.eventId, backing.calendarId, CalendarContract.Attendees.ATTENDEE_STATUS_ACCEPTED, "Accepted")
            CalendarPinInternalType.MAYBE -> rsvp(backing.eventId, backing.calendarId, CalendarContract.Attendees.ATTENDEE_STATUS_TENTATIVE, "Maybe")
            CalendarPinInternalType.DECLINE -> rsvp(backing.eventId, backing.calendarId, CalendarContract.Attendees.ATTENDEE_STATUS_DECLINED, "Declined")
            CalendarPinInternalType.CANCEL -> cancel(backing.eventId, backing.startMillis)
            CalendarPinInternalType.MOVE -> {
                val newStart = attributes.pickedStart() ?: return failed("No new time in $attributes")
                val allDay = TimelineItem.Flag.IS_ALL_DAY in pin.content.flags
                val newStartMillis = newStart.asEventStart(allDay, TimeZone.currentSystemDefault())
                    .toEpochMilliseconds()
                if (newStartMillis == backing.startMillis) {
                    TimelineActionResult(success = false, icon = TimelineIcon.GenericWarning, title = "Same time as before")
                } else {
                    move(backing.eventId, backing.startMillis, newStartMillis)
                }
            }
            CalendarPinInternalType.DELETE -> if (deletePress.isSecond(pin.itemId)) {
                delete(backing.eventId, backing.startMillis)
            } else {
                TimelineActionResult(success = false, icon = TimelineIcon.GenericWarning, title = "Choose Delete again to confirm")
            }
            else -> failed("Unknown calendar internal type: $internalType")
        }
    }

    private fun rsvp(eventId: Long, calendarId: Long, status: Int, resultTitle: String): TimelineActionResult {
        val owner = lookupOwnerEmail(calendarId) ?: return failed("No owner email for calendar $calendarId")
        val values = ContentValues().apply {
            put(CalendarContract.Attendees.ATTENDEE_STATUS, status)
        }
        val rows = try {
            contentResolver.update(
                CalendarContract.Attendees.CONTENT_URI,
                values,
                "${CalendarContract.Attendees.EVENT_ID} = ? AND ${CalendarContract.Attendees.ATTENDEE_EMAIL} = ?",
                arrayOf(eventId.toString(), owner),
            )
        } catch (e: SecurityException) {
            logger.w(e) { "RSVP denied: missing WRITE_CALENDAR?" }
            return failed("Permission denied")
        }
        return if (rows > 0) {
            TimelineActionResult(success = true, icon = TimelineIcon.ResultSent, title = resultTitle)
        } else {
            failed("No attendee row for $owner on event $eventId")
        }
    }

    /** Deletes the event, or of a recurring one only the occurrence the pin is for. */
    private fun delete(eventId: Long, startMillis: Long): TimelineActionResult {
        val uri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId)
        val deleted = try {
            when {
                // A changed occurrence: without its row the original one would come back
                isOccurrence(eventId) -> contentResolver.update(uri, canceled(), null, null) > 0
                isRecurring(eventId) -> cancelOccurrence(eventId, startMillis)
                else -> contentResolver.delete(uri, null, null) > 0
            }
        } catch (e: SecurityException) {
            logger.w(e) { "Delete denied: missing WRITE_CALENDAR?" }
            return failed("Permission denied")
        }
        return if (deleted) {
            TimelineActionResult(success = true, icon = TimelineIcon.ResultDeleted, title = "Deleted")
        } else {
            failed("Failed to delete event $eventId")
        }
    }

    /** Moves the event, or of a recurring one only the occurrence the pin is for. It stays as long. */
    private fun move(eventId: Long, startMillis: Long, newStartMillis: Long): TimelineActionResult {
        val moved = try {
            if (!isOccurrence(eventId) && isRecurring(eventId)) {
                val uri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_EXCEPTION_URI, eventId)
                // The provider works out the end: it doesn't take one here
                val values = ContentValues().apply {
                    put(CalendarContract.Events.ORIGINAL_INSTANCE_TIME, startMillis)
                    put(CalendarContract.Events.DTSTART, newStartMillis)
                }
                contentResolver.insert(uri, values) != null
            } else {
                moveSingle(eventId, newStartMillis - startMillis)
            }
        } catch (e: SecurityException) {
            logger.w(e) { "Move denied: missing WRITE_CALENDAR?" }
            return failed("Permission denied")
        }
        return if (moved) {
            TimelineActionResult(success = true, icon = TimelineIcon.GenericConfirmation, title = "Moved")
        } else {
            failed("Failed to move event $eventId")
        }
    }

    private fun moveSingle(eventId: Long, byMillis: Long): Boolean {
        val uri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId)
        val values = ContentValues()
        contentResolver.query(
            uri,
            arrayOf(CalendarContract.Events.DTSTART, CalendarContract.Events.DTEND),
            null, null, null,
        )?.use { c ->
            if (c.moveToFirst()) {
                values.put(CalendarContract.Events.DTSTART, c.getLong(0) + byMillis)
                // Without an end it has a duration, which stays
                if (!c.isNull(1)) values.put(CalendarContract.Events.DTEND, c.getLong(1) + byMillis)
            }
        }
        return values.size() > 0 && contentResolver.update(uri, values, null, null) > 0
    }

    private fun canceled() = ContentValues().apply {
        put(CalendarContract.Events.STATUS, CalendarContract.Events.STATUS_CANCELED)
    }

    private fun cancelOccurrence(eventId: Long, startMillis: Long): Boolean {
        val uri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_EXCEPTION_URI, eventId)
        val values = canceled().apply {
            put(CalendarContract.Events.ORIGINAL_INSTANCE_TIME, startMillis)
        }
        return contentResolver.insert(uri, values) != null
    }

    private fun cancel(eventId: Long, startMillis: Long): TimelineActionResult {
        val recurring = isRecurring(eventId)
        val rows = try {
            if (recurring) {
                val uri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_EXCEPTION_URI, eventId)
                val values = ContentValues().apply {
                    put(CalendarContract.Events.ORIGINAL_INSTANCE_TIME, startMillis)
                    put(CalendarContract.Events.STATUS, CalendarContract.Events.STATUS_CANCELED)
                }
                if (contentResolver.insert(uri, values) != null) 1 else 0
            } else {
                val uri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId)
                val values = ContentValues().apply {
                    put(CalendarContract.Events.STATUS, CalendarContract.Events.STATUS_CANCELED)
                }
                contentResolver.update(uri, values, null, null)
            }
        } catch (e: SecurityException) {
            logger.w(e) { "Cancel denied: missing WRITE_CALENDAR?" }
            return failed("Permission denied")
        }
        return if (rows > 0) {
            TimelineActionResult(success = true, icon = TimelineIcon.ResultSent, title = "Canceled")
        } else {
            failed("Failed to cancel event $eventId")
        }
    }

    private fun lookupOwnerEmail(calendarId: Long): String? {
        val uri = ContentUris.withAppendedId(CalendarContract.Calendars.CONTENT_URI, calendarId)
        contentResolver.query(
            uri,
            arrayOf(CalendarContract.Calendars.OWNER_ACCOUNT),
            null, null, null,
        )?.use { c ->
            if (c.moveToFirst()) return c.getString(0)
        }
        return null
    }

    private fun isRecurring(eventId: Long): Boolean {
        val uri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId)
        contentResolver.query(
            uri,
            arrayOf(CalendarContract.Events.RRULE, CalendarContract.Events.RDATE),
            null, null, null,
        )?.use { c ->
            if (c.moveToFirst()) {
                val rrule = c.getString(0)
                val rdate = c.getString(1)
                return !rrule.isNullOrEmpty() || !rdate.isNullOrEmpty()
            }
        }
        return false
    }

    /** Whether this is a single occurrence of a recurring event, changed and so with a row of its own. */
    private fun isOccurrence(eventId: Long): Boolean {
        val uri = ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId)
        contentResolver.query(
            uri,
            arrayOf(CalendarContract.Events.ORIGINAL_ID, CalendarContract.Events.ORIGINAL_SYNC_ID),
            null, null, null,
        )?.use { c ->
            if (c.moveToFirst()) {
                return !c.getString(0).isNullOrEmpty() || !c.getString(1).isNullOrEmpty()
            }
        }
        return false
    }

    private fun failed(reason: String): TimelineActionResult {
        logger.w { reason }
        return TimelineActionResult(success = false, icon = TimelineIcon.ResultFailed, title = "Failed")
    }

    private data class ParsedBackingId(val calendarId: Long, val eventId: Long, val startMillis: Long)

    private fun parseBackingId(backingId: String): ParsedBackingId? {
        // Format: "<calendarId>T<baseEventId>T<Instant string>" (see generateCompositeBackingId).
        val parts = backingId.split("T", limit = 3)
        if (parts.size != 3) return null
        val calendarId = parts[0].toLongOrNull() ?: return null
        val eventId = parts[1].toLongOrNull() ?: return null
        val startMillis = kotlin.time.Instant.parse(parts[2]).toEpochMilliseconds()
        return ParsedBackingId(calendarId, eventId, startMillis)
    }
}
