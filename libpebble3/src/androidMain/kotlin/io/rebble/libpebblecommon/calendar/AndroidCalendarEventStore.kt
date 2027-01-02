package io.rebble.libpebblecommon.calendar

import android.content.ContentProviderOperation
import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.OperationApplicationException
import android.database.Cursor
import android.net.Uri
import android.os.RemoteException
import android.provider.CalendarContract
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Reminders
import co.touchlab.kermit.Logger
import kotlinx.datetime.IllegalTimeZoneException
import kotlinx.datetime.TimeZone
import kotlin.time.Instant

internal class AndroidCalendarEventStore(
    private val contentResolver: ContentResolver,
) : CalendarEventStore {
    private val logger = Logger.withTag("AndroidCalendarEventStore")

    override fun recurrence(eventId: Long): CalendarRecurrence? = query(eventId) {
        val seriesId = text(Events.ORIGINAL_ID)?.toLongOrNull()
        when {
            seriesId != null -> query(seriesId) { toRecurrence() } ?: CalendarRecurrence(null, TimeZone.UTC)
            // An occurrence of which we can't tell the series
            text(Events.ORIGINAL_SYNC_ID) != null -> CalendarRecurrence(null, TimeZone.UTC)
            text(Events.RRULE) != null || text(Events.RDATE) != null -> toRecurrence()
            else -> null
        }
    }

    private fun Cursor.toRecurrence() = CalendarRecurrence(text(Events.RRULE), timeZone())

    private fun Cursor.timeZone(): TimeZone {
        val name = text(Events.EVENT_TIMEZONE)
        if (long(Events.ALL_DAY) == 1L || name == null) return TimeZone.UTC
        return try {
            TimeZone.of(name)
        } catch (e: IllegalTimeZoneException) {
            TimeZone.currentSystemDefault()
        }
    }

    override fun reminders(eventId: Long): List<Int> = buildList {
        contentResolver.query(
            Reminders.CONTENT_URI, arrayOf(Reminders.MINUTES),
            "${Reminders.EVENT_ID} = ?", arrayOf(eventId.toString()), null,
        )?.use { while (it.moveToNext()) add(it.getInt(0)) }
    }

    override fun edit(eventId: Long, occurrence: Instant?, edit: CalendarEdit): Boolean = try {
        if (occurrence == null) editAll(eventId, edit) else editOccurrence(eventId, occurrence, edit)
    } catch (e: SecurityException) {
        logger.w(e) { "Edit denied: missing WRITE_CALENDAR?" }
        false
    } catch (e: IllegalArgumentException) {
        logger.w(e) { "The calendar didn't take the edit" }
        false
    } catch (e: OperationApplicationException) {
        logger.w(e) { "The calendar didn't take the edit" }
        false
    } catch (e: RemoteException) {
        logger.w(e) { "No calendar" }
        false
    }

    private fun editOccurrence(eventId: Long, occurrence: Instant, edit: CalendarEdit): Boolean {
        val isSeries = query(eventId) { text(Events.ORIGINAL_ID) == null && text(Events.ORIGINAL_SYNC_ID) == null }
            ?: return false
        // A changed occurrence already has an event of its own
        if (!isSeries) return editEvent(eventId, edit, isOccurrence = true)
        val exception = ContentValues().apply {
            put(Events.ORIGINAL_INSTANCE_TIME, occurrence.toEpochMilliseconds())
            if (edit == CalendarEdit.Delete) put(Events.STATUS, Events.STATUS_CANCELED)
        }
        // Copies the series into an event for this occurrence
        val uri = contentResolver.insert(
            ContentUris.withAppendedId(Events.CONTENT_EXCEPTION_URI, eventId), exception,
        ) ?: return false
        return edit == CalendarEdit.Delete || editEvent(ContentUris.parseId(uri), edit, isOccurrence = true)
    }

    private fun editAll(eventId: Long, edit: CalendarEdit): Boolean {
        val (seriesId, isSeries) = query(eventId) {
            text(Events.ORIGINAL_ID)?.toLongOrNull().let { it ?: eventId } to
                (text(Events.RRULE) != null || text(Events.RDATE) != null)
        } ?: return false
        return when {
            seriesId != eventId -> {
                // An occurrence that was changed before: it doesn't follow its series
                editSeries(seriesId, edit) && (editEvent(eventId, edit, isOccurrence = true) || edit == CalendarEdit.Delete)
            }
            isSeries -> editSeries(eventId, edit)
            else -> editEvent(eventId, edit, isOccurrence = false)
        }
    }

    /** Changes an event that doesn't repeat itself. */
    private fun editEvent(id: Long, edit: CalendarEdit, isOccurrence: Boolean): Boolean = when (edit) {
        is CalendarEdit.Times -> update(id) {
            put(Events.DTSTART, edit.start.toEpochMilliseconds())
            put(Events.DTEND, edit.end.toEpochMilliseconds())
            putNull(Events.DURATION)
        }
        CalendarEdit.Delete ->
            // Without the event of an occurrence, the original one would come back
            if (isOccurrence) update(id) { put(Events.STATUS, Events.STATUS_CANCELED) } else delete(id)
        else -> editDetails(id, edit)
    }

    private fun editSeries(id: Long, edit: CalendarEdit): Boolean = when (edit) {
        is CalendarEdit.Times -> moveSeries(id, edit)
        CalendarEdit.Delete -> delete(id)
        else -> editDetails(id, edit)
    }

    private fun editDetails(id: Long, edit: CalendarEdit): Boolean = when (edit) {
        is CalendarEdit.Title -> update(id) { put(Events.TITLE, edit.text) }
        is CalendarEdit.Place -> update(id) { put(Events.EVENT_LOCATION, edit.text) }
        is CalendarEdit.Reminder -> {
            contentResolver.delete(Reminders.CONTENT_URI, "${Reminders.EVENT_ID} = ?", arrayOf(id.toString()))
            edit.minutesBefore == null || contentResolver.insert(
                Reminders.CONTENT_URI,
                ContentValues().apply {
                    put(Reminders.EVENT_ID, id)
                    put(Reminders.MINUTES, edit.minutesBefore)
                    put(Reminders.METHOD, Reminders.METHOD_ALERT)
                },
            ) != null
        }
        is CalendarEdit.Times, CalendarEdit.Delete -> false
    }

    private fun moveSeries(id: Long, edit: CalendarEdit.Times): Boolean {
        val length = edit.end - edit.start
        val (shift, timeZone, values) = query(id) {
            val timeZone = timeZone()
            val shift = WallClockShift.between(edit.oldStart, edit.start, timeZone)
            val rule = text(Events.RRULE)?.let { shiftRecurrenceRule(it, shift) ?: return false }
            val start = shift.applyTo(Instant.fromEpochMilliseconds(long(Events.DTSTART)), timeZone)
            Triple(shift, timeZone, ContentValues().apply {
                put(Events.DTSTART, start.toEpochMilliseconds())
                // A repeating event has a duration in place of an end
                put(Events.DURATION, if (edit.allDay) "P${length.inWholeDays}D" else "P${length.inWholeSeconds}S")
                putNull(Events.DTEND)
                rule?.let { put(Events.RRULE, it) }
                for (dates in listOf(Events.RDATE, Events.EXDATE)) {
                    text(dates)?.let { put(dates, it.shiftDates(shift)) }
                }
            })
        } ?: return false
        // The changed and deleted occurrences are told by the start they had. They come first: the calendar
        // works out all occurrences again when the series changes.
        val operations = ArrayList<ContentProviderOperation>()
        contentResolver.query(
            Events.CONTENT_URI, arrayOf(Events._ID, Events.ORIGINAL_INSTANCE_TIME),
            "${Events.ORIGINAL_ID} = ? AND ${Events.DELETED} = 0", arrayOf(id.toString()), null,
        )?.use {
            while (it.moveToNext()) {
                val start = shift.applyTo(Instant.fromEpochMilliseconds(it.getLong(1)), timeZone)
                operations += ContentProviderOperation.newUpdate(uri(it.getLong(0)))
                    .withValue(Events.ORIGINAL_INSTANCE_TIME, start.toEpochMilliseconds()).build()
            }
        }
        operations += ContentProviderOperation.newUpdate(uri(id)).withValues(values).withExpectedCount(1).build()
        contentResolver.applyBatch(CalendarContract.AUTHORITY, operations)
        return true
    }

    private fun uri(id: Long): Uri = ContentUris.withAppendedId(Events.CONTENT_URI, id)

    private fun update(id: Long, values: ContentValues.() -> Unit): Boolean =
        contentResolver.update(uri(id), ContentValues().apply(values), null, null) > 0

    private fun delete(id: Long): Boolean = contentResolver.delete(uri(id), null, null) > 0

    private inline fun <T> query(id: Long, read: Cursor.() -> T): T? =
        contentResolver.query(uri(id), COLUMNS, null, null, null)
            ?.use { if (it.moveToFirst()) it.read() else null }

    private fun Cursor.text(column: String): String? =
        getString(COLUMNS.indexOf(column))?.takeIf { it.isNotEmpty() }

    private fun Cursor.long(column: String): Long = getLong(COLUMNS.indexOf(column))

    private companion object {
        val COLUMNS = arrayOf(
            Events.ORIGINAL_ID, Events.ORIGINAL_SYNC_ID, Events.RRULE, Events.RDATE, Events.EXDATE,
            Events.EVENT_TIMEZONE, Events.ALL_DAY, Events.DTSTART,
        )
    }
}
