package io.rebble.libpebblecommon.calendar

import io.rebble.libpebblecommon.database.entity.BaseAction
import io.rebble.libpebblecommon.database.entity.BaseAttribute
import io.rebble.libpebblecommon.database.entity.TimelinePin
import io.rebble.libpebblecommon.packets.blobdb.TimelineAttribute
import io.rebble.libpebblecommon.packets.blobdb.TimelineIcon
import io.rebble.libpebblecommon.packets.blobdb.TimelineItem
import io.rebble.libpebblecommon.services.blobdb.TimelineActionQuestion
import io.rebble.libpebblecommon.services.blobdb.TimelineActionResult
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** A change to an event in the phone's calendar. */
sealed class CalendarEdit {
    /** New times, of an all-day event midnight UTC of its first day and of the day after its last. */
    data class Times(
        val oldStart: Instant,
        val start: Instant,
        val end: Instant,
        val allDay: Boolean,
    ) : CalendarEdit()

    data class Title(val text: String) : CalendarEdit()
    data class Place(val text: String) : CalendarEdit()

    /** One reminder, or none, in place of those there are. */
    data class Reminder(val minutesBefore: Int?) : CalendarEdit()
    data object Delete : CalendarEdit()
}

/** The rule of a repeating event, and the time zone it repeats in. */
data class CalendarRecurrence(val rule: String?, val timeZone: TimeZone)

interface CalendarEventStore {
    /** How the event repeats that it is or that it is an occurrence of, or null if it doesn't. */
    fun recurrence(eventId: Long): CalendarRecurrence?

    fun reminders(eventId: Long): List<Int>

    /**
     * @param occurrence the start of the only occurrence to change, or null for the whole event
     * @return false if that wasn't possible
     */
    fun edit(eventId: Long, occurrence: Instant?, edit: CalendarEdit): Boolean
}

/**
 * Carries out the actions of a calendar pin that change the event, asking on the watch for what is
 * still open: which reminder, and which occurrences of a repeating event.
 */
internal class CalendarEditor(
    private val store: CalendarEventStore,
    private val timeZone: () -> TimeZone = { TimeZone.currentSystemDefault() },
) {
    private class Choice(val title: String, val subtitle: String? = null, val next: () -> TimelineActionResult)

    private var open: Pair<Uuid, List<Choice>>? = null

    fun start(
        pin: TimelinePin,
        eventId: Long,
        occurrence: Instant,
        action: BaseAction,
        attributes: List<TimelineItem.Attribute>,
    ): TimelineActionResult {
        open = null
        val target = Target(pin.itemId, eventId, occurrence)
        return when (action.internalType) {
            CalendarPinInternalType.MOVE -> move(target, pin, action, attributes)
            CalendarPinInternalType.RENAME -> text(attributes)?.let { which(target, CalendarEdit.Title(it)) }
                ?: failed("No text")
            CalendarPinInternalType.PLACE -> text(attributes)?.let { which(target, CalendarEdit.Place(it)) }
                ?: failed("No text")
            CalendarPinInternalType.REMINDER -> reminder(target, TimelineItem.Flag.IS_ALL_DAY in pin.content.flags)
            CalendarPinInternalType.DELETE -> which(target, CalendarEdit.Delete)
            else -> failed("Unknown action")
        }
    }

    /** The answer to the last question. */
    fun choose(itemId: Uuid, actionId: UByte): TimelineActionResult {
        val choice = open?.takeIf { it.first == itemId }?.second
            ?.getOrNull(actionId.toInt() - TimelineActionQuestion.FIRST_ID)
        open = null
        return choice?.next?.invoke() ?: failed("Please try again")
    }

    private class Target(val itemId: Uuid, val eventId: Long, val occurrence: Instant)

    private fun ask(target: Target, title: String, choices: List<Choice>): TimelineActionResult {
        open = target.itemId to choices
        return TimelineActionQuestion(title, choices.map { it.title to it.subtitle })
    }

    private fun move(
        target: Target,
        pin: TimelinePin,
        action: BaseAction,
        attributes: List<TimelineItem.Attribute>,
    ): TimelineActionResult {
        val picked = attributes.pickedTimes()
        if (picked.isEmpty()) return failed("No new time")
        val allDay = TimelineItem.Flag.IS_ALL_DAY in pin.content.flags
        // The watch sends midnight of its time zone for an all-day event, and of the last day, not the next
        val startOfDay = { time: Instant -> time.toLocalDateTime(timeZone()).date.atStartOfDayIn(TimeZone.UTC) }
        val oldEnd = action.attributes.filterIsInstance<BaseAttribute.UIntAttribute>()
            .firstOrNull { it.attribute == TimelineAttribute.Timestamp }
            ?.let { Instant.fromEpochSeconds(it.value.toLong()) + if (allDay) 1.days else 0.days }
            ?: return failed("No end")
        val start = if (allDay) startOfDay(picked[0]) else picked[0]
        val end = when {
            picked.size < 2 -> start + (oldEnd - target.occurrence)
            allDay -> startOfDay(picked[1]) + 1.days
            else -> picked[1]
        }
        // The watch only knows seconds and sets them to 0
        val sameStart = (start - target.occurrence).absoluteValue < 1.minutes
        return when {
            end < start || (allDay && end == start) -> failed("Ends before it starts")
            sameStart && (end - oldEnd).absoluteValue < 1.minutes -> failed("Same time as before")
            else -> which(target, CalendarEdit.Times(target.occurrence, start, end, allDay))
        }
    }

    private fun reminder(target: Target, allDay: Boolean): TimelineActionResult {
        val now = store.reminders(target.eventId)
        val options = if (allDay) ALL_DAY_REMINDERS else REMINDERS
        val choices = options.map { (minutes, title) ->
            val isSet = if (minutes == null) now.isEmpty() else minutes in now
            Choice(title, if (isSet) "Now" else null) { which(target, CalendarEdit.Reminder(minutes)) }
        }
        return ask(target, "Remind me", choices)
    }

    private fun which(target: Target, edit: CalendarEdit): TimelineActionResult {
        val onlyThisOne = Choice("Only this one") { apply(target, edit, all = false) }
        val all = Choice("All of them") { apply(target, edit, all = true) }
        val keep = Choice("Keep") {
            TimelineActionResult(success = true, icon = TimelineIcon.ResultDismissed, title = "Not deleted")
        }
        val recurrence = store.recurrence(target.eventId)
        return when {
            recurrence == null && edit == CalendarEdit.Delete ->
                ask(target, "Delete this event?", listOf(Choice("Delete") { apply(target, edit, all = true) }, keep))
            recurrence == null -> apply(target, edit, all = true)
            edit == CalendarEdit.Delete -> ask(target, "Delete which?", listOf(onlyThisOne, all, keep))
            edit is CalendarEdit.Times && !canMoveAll(recurrence, edit) ->
                ask(target, "This event repeats", listOf(onlyThisOne))
            else -> ask(target, "This event repeats", listOf(onlyThisOne, all))
        }
    }

    private fun canMoveAll(recurrence: CalendarRecurrence, edit: CalendarEdit.Times): Boolean {
        val shift = WallClockShift.between(edit.oldStart, edit.start, recurrence.timeZone)
        return recurrence.rule?.let { shiftRecurrenceRule(it, shift) } != null
    }

    private fun apply(target: Target, edit: CalendarEdit, all: Boolean): TimelineActionResult {
        if (!store.edit(target.eventId, if (all) null else target.occurrence, edit)) return failed("Failed")
        return if (edit == CalendarEdit.Delete) {
            TimelineActionResult(success = true, icon = TimelineIcon.ResultDeleted, title = "Deleted", removesPin = true)
        } else {
            // A pin is of one start: at another one, the next sync makes a new pin
            val moved = edit is CalendarEdit.Times && edit.start != edit.oldStart
            TimelineActionResult(success = true, icon = TimelineIcon.GenericConfirmation, title = "Changed", removesPin = moved)
        }
    }

    private fun failed(reason: String) =
        TimelineActionResult(success = false, icon = TimelineIcon.ResultFailed, title = reason)

    private fun text(attributes: List<TimelineItem.Attribute>): String? =
        attributes.firstOrNull { it.attributeId.get() == TimelineAttribute.Title.id }
            ?.content?.get()?.toByteArray()?.decodeToString()
            // Dictation ends with a full stop
            ?.trim { it.isWhitespace() || it == '\u0000' }?.removeSuffix(".")?.takeIf { it.isNotBlank() }

    private companion object {
        const val HOUR = 60
        const val DAY = 24 * HOUR
        val REMINDERS = listOf(
            0 to "At the start",
            5 to "5 minutes before",
            10 to "10 minutes before",
            15 to "15 minutes before",
            30 to "30 minutes before",
            HOUR to "1 hour before",
            2 * HOUR to "2 hours before",
            DAY to "1 day before",
            7 * DAY to "1 week before",
            null to "Never",
        )

        // Before midnight, when the day starts
        val ALL_DAY_REMINDERS = listOf(
            6 * HOUR to "The day before, 18:00",
            15 * HOUR to "The day before, 9:00",
            DAY + 15 * HOUR to "2 days before, 9:00",
            6 * DAY + 15 * HOUR to "1 week before, 9:00",
            null to "Never",
        )
    }
}

/** The start and maybe the end picked on the watch: Timestamp attributes, in little-endian seconds. */
internal fun List<TimelineItem.Attribute>.pickedTimes(): List<Instant> =
    filter { it.attributeId.get() == TimelineAttribute.Timestamp.id }
        .map { it.content.get() }
        .filter { it.size == 4 }
        .map { content ->
            val seconds = content.foldIndexed(0L) { i, sum, byte -> sum or (byte.toLong() shl (8 * i)) }
            Instant.fromEpochSeconds(seconds)
        }
