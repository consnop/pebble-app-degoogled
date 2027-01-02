package io.rebble.libpebblecommon.calendar

import io.rebble.libpebblecommon.database.entity.CalendarEntity
import io.rebble.libpebblecommon.database.entity.TimelinePin
import io.rebble.libpebblecommon.packets.blobdb.TimelineAttribute
import io.rebble.libpebblecommon.packets.blobdb.TimelineItem
import io.rebble.libpebblecommon.services.blobdb.TimelineActionQuestion
import io.rebble.libpebblecommon.services.blobdb.TimelineActionResult
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.uuid.Uuid

class CalendarChangeTest {
    private val berlin = TimeZone.of("Europe/Berlin")

    private class Store : CalendarEventStore {
        var recurrence: CalendarRecurrence? = null
        var reminders = listOf(15)
        val edits = mutableListOf<Pair<Instant?, CalendarEdit>>()
        override fun recurrence(eventId: Long) = recurrence
        override fun reminders(eventId: Long) = reminders
        override fun edit(eventId: Long, occurrence: Instant?, edit: CalendarEdit): Boolean {
            assertEquals(3L, eventId)
            return edits.add(occurrence to edit)
        }
    }

    private val store = Store()
    private val editor = CalendarEditor(store) { berlin }
    private val start = Instant.parse("2027-01-04T10:00:00Z")

    private fun pin(
        canModify: Boolean = true,
        supportsActions: Boolean = true,
        attendees: List<EventAttendee> = emptyList(),
        allDay: Boolean = false,
    ): TimelinePin {
        val startTime = if (allDay) Instant.parse("2027-01-04T00:00:00Z") else start
        val event = CalendarEvent(
            id = "1", calendarId = "2", title = "Dentist", description = "", location = null,
            startTime = startTime, endTime = startTime + if (allDay) 2.days else 1.hours, allDay = allDay,
            attendees = attendees, recurs = false, reminders = emptyList(),
            availability = CalendarEvent.Availability.Busy,
            status = CalendarEvent.Status.Confirmed, baseEventId = "3", canModify = canModify,
        )
        val calendar = CalendarEntity(
            platformId = "2", name = "Home", ownerName = "me", ownerId = "me", color = 0,
            enabled = true, syncEvents = true, visible = true,
        )
        return event.toTimelinePin(calendar, supportsActions)
    }

    private fun TimelinePin.types() = content.actions.map { it.internalType }

    private fun TimelinePin.invoke(type: String, vararg attributes: TimelineItem.Attribute): TimelineActionResult {
        val startTime = if (TimelineItem.Flag.IS_ALL_DAY in content.flags) Instant.parse("2027-01-04T00:00:00Z") else start
        return editor.start(this, 3, startTime, content.actions.first { it.internalType == type }, attributes.toList())
    }

    private fun TimelinePin.choose(result: TimelineActionResult, title: String): TimelineActionResult {
        val index = assertIs<TimelineActionQuestion>(result).choices.indexOfFirst { it.first == title }
        assertTrue(index >= 0, "no $title in ${result.choices}")
        return editor.choose(itemId, (TimelineActionQuestion.FIRST_ID + index).toUByte())
    }

    private fun time(text: String): TimelineItem.Attribute {
        val seconds = Instant.parse(text).epochSeconds
        return TimelineItem.Attribute(TimelineAttribute.Timestamp.id, UByteArray(4) { (seconds shr (8 * it)).toUByte() })
    }

    private fun words(text: String) =
        TimelineItem.Attribute(TimelineAttribute.Title.id, text.encodeToByteArray().toUByteArray())

    @Test
    fun onlyEventsInWritableCalendarsCanBeChanged() {
        assertEquals(
            listOf<String?>(
                CalendarPinInternalType.MOVE, CalendarPinInternalType.RENAME, CalendarPinInternalType.PLACE,
                CalendarPinInternalType.REMINDER, CalendarPinInternalType.DELETE,
            ),
            pin().types(),
        )
        assertEquals(emptyList(), pin(canModify = false).types())
        assertEquals(emptyList(), pin(supportsActions = false).types())
    }

    @Test
    fun othersEventsCannotBeMovedOrRenamed() {
        fun me(isOrganizer: Boolean) = listOf(
            EventAttendee(
                name = "Me", email = "me", role = null, isOrganizer = isOrganizer,
                isCurrentUser = true, attendanceStatus = EventAttendee.AttendanceStatus.Accepted,
            ),
        )
        val mine = pin(attendees = me(isOrganizer = true)).types()
        val theirs = pin(attendees = me(isOrganizer = false)).types()
        for (type in listOf(CalendarPinInternalType.MOVE, CalendarPinInternalType.RENAME, CalendarPinInternalType.PLACE)) {
            assertTrue(type in mine)
            assertFalse(type in theirs)
        }
        assertTrue(CalendarPinInternalType.REMINDER in theirs)
        assertTrue(CalendarPinInternalType.DELETE in theirs)
    }

    @Test
    fun changesStartAndEnd() {
        val result = pin().invoke(CalendarPinInternalType.MOVE, time("2027-01-04T13:30:00Z"), time("2027-01-04T15:00:00Z"))
        assertTrue(result.success)
        assertTrue(result.removesPin)
        val edit = CalendarEdit.Times(start, Instant.parse("2027-01-04T13:30:00Z"), Instant.parse("2027-01-04T15:00:00Z"), false)
        assertEquals(listOf<Pair<Instant?, CalendarEdit>>(null to edit), store.edits)
    }

    @Test
    fun keepsTheLengthWithoutAnEnd() {
        pin().invoke(CalendarPinInternalType.MOVE, time("2027-01-05T10:00:00Z"))
        val moved = start + 1.days
        assertEquals<CalendarEdit>(CalendarEdit.Times(start, moved, moved + 1.hours, false), store.edits.single().second)
    }

    @Test
    fun aChangedEndKeepsThePin() {
        val result = pin().invoke(CalendarPinInternalType.MOVE, time("2027-01-04T10:00:00Z"), time("2027-01-04T12:00:00Z"))
        assertTrue(result.success)
        assertFalse(result.removesPin)
    }

    @Test
    fun refusesAnEndBeforeTheStartAndNoChange() {
        assertFalse(pin().invoke(CalendarPinInternalType.MOVE, time("2027-01-04T10:00:00Z"), time("2027-01-03T12:00:00Z")).success)
        assertFalse(pin().invoke(CalendarPinInternalType.MOVE, time("2027-01-04T10:00:00Z"), time("2027-01-04T11:00:00Z")).success)
        assertFalse(pin().invoke(CalendarPinInternalType.MOVE).success)
        assertTrue(store.edits.isEmpty())
    }

    @Test
    fun allDayEventsAreInUtcAndEndOnTheNextDay() {
        // Midnight of the 5th and the 8th in Berlin
        pin(allDay = true).invoke(CalendarPinInternalType.MOVE, time("2027-01-04T23:00:00Z"), time("2027-01-07T23:00:00Z"))
        val first = Instant.parse("2027-01-05T00:00:00Z")
        val old = Instant.parse("2027-01-04T00:00:00Z")
        assertEquals<CalendarEdit>(CalendarEdit.Times(old, first, first + 4.days, true), store.edits.single().second)
        store.edits.clear()
        // Two days long, as before
        pin(allDay = true).invoke(CalendarPinInternalType.MOVE, time("2027-01-04T23:00:00Z"))
        assertEquals<CalendarEdit>(CalendarEdit.Times(old, first, first + 2.days, true), store.edits.single().second)
    }

    @Test
    fun takesDictatedTitlesAndPlaces() {
        pin().invoke(CalendarPinInternalType.RENAME, words("Zahnärztin."))
        pin().invoke(CalendarPinInternalType.PLACE, words("Main Street 3"))
        assertEquals(listOf(CalendarEdit.Title("Zahnärztin"), CalendarEdit.Place("Main Street 3")), store.edits.map { it.second })
        assertFalse(pin().invoke(CalendarPinInternalType.RENAME, words(" ")).success)
        assertFalse(pin().invoke(CalendarPinInternalType.RENAME).success)
    }

    @Test
    fun asksForTheReminder() {
        val pin = pin()
        val question = pin.invoke(CalendarPinInternalType.REMINDER)
        assertEquals("Now", assertIs<TimelineActionQuestion>(question).choices.single { it.second != null }.second)
        assertTrue(pin.choose(question, "1 hour before").success)
        assertEquals<CalendarEdit>(CalendarEdit.Reminder(60), store.edits.single().second)
        assertTrue(pin.choose(pin.invoke(CalendarPinInternalType.REMINDER), "Never").success)
        assertEquals<CalendarEdit>(CalendarEdit.Reminder(null), store.edits.last().second)
    }

    @Test
    fun asksBeforeDeleting() {
        val pin = pin()
        assertFalse(pin.choose(pin.invoke(CalendarPinInternalType.DELETE), "Keep").removesPin)
        assertTrue(store.edits.isEmpty())
        val result = pin.choose(pin.invoke(CalendarPinInternalType.DELETE), "Delete")
        assertTrue(result.success && result.removesPin)
        assertEquals(listOf<Pair<Instant?, CalendarEdit>>(null to CalendarEdit.Delete), store.edits)
    }

    @Test
    fun asksWhichOfARepeatingEvent() {
        store.recurrence = CalendarRecurrence("FREQ=WEEKLY;BYDAY=MO", berlin)
        val pin = pin()
        pin.choose(pin.invoke(CalendarPinInternalType.RENAME, words("A")), "Only this one")
        pin.choose(pin.invoke(CalendarPinInternalType.RENAME, words("B")), "All of them")
        pin.choose(pin.choose(pin.invoke(CalendarPinInternalType.REMINDER), "At the start"), "Only this one")
        assertEquals(
            listOf<Pair<Instant?, CalendarEdit>>(
                start to CalendarEdit.Title("A"), null to CalendarEdit.Title("B"), start to CalendarEdit.Reminder(0),
            ),
            store.edits,
        )
    }

    @Test
    fun movesAllOnlyIfTheRuleCanFollow() {
        fun titles(rule: String): List<String> {
            store.recurrence = CalendarRecurrence(rule, berlin)
            val result = pin().invoke(CalendarPinInternalType.MOVE, time("2027-01-05T10:00:00Z"))
            return assertIs<TimelineActionQuestion>(result).choices.map { it.first }
        }
        assertEquals(listOf("Only this one", "All of them"), titles("FREQ=WEEKLY;BYDAY=MO"))
        assertEquals(listOf("Only this one"), titles("FREQ=WEEKLY;BYDAY=MO,TH"))
    }

    @Test
    fun anAnswerCountsOnceAndForItsEvent() {
        val pin = pin()
        val first = TimelineActionQuestion.FIRST_ID.toUByte()
        pin.invoke(CalendarPinInternalType.DELETE)
        assertFalse(editor.choose(Uuid.random(), first).success)
        assertFalse(editor.choose(pin.itemId, first).success)
        pin.invoke(CalendarPinInternalType.DELETE)
        assertTrue(editor.choose(pin.itemId, first).success)
        assertFalse(editor.choose(pin.itemId, first).success)
        assertEquals(1, store.edits.size)
    }

    private fun shift(from: String, to: String) = WallClockShift.between(Instant.parse(from), Instant.parse(to), berlin)

    @Test
    fun shiftsRules() {
        val nextDay = shift("2027-01-04T10:00:00Z", "2027-01-05T11:00:00Z")
        val later = shift("2027-01-04T10:00:00Z", "2027-01-04T12:30:00Z")
        assertEquals("FREQ=WEEKLY;BYDAY=TU", shiftRecurrenceRule("FREQ=WEEKLY;BYDAY=MO", nextDay))
        assertEquals("FREQ=WEEKLY;BYDAY=MO", shiftRecurrenceRule("FREQ=WEEKLY;BYDAY=SU", nextDay))
        assertEquals("FREQ=WEEKLY;INTERVAL=2;COUNT=5", shiftRecurrenceRule("FREQ=WEEKLY;INTERVAL=2;COUNT=5", nextDay))
        assertEquals("FREQ=DAILY;UNTIL=20270201", shiftRecurrenceRule("FREQ=DAILY;UNTIL=20270131", nextDay))
        assertEquals("FREQ=DAILY;UNTIL=20270131T233000Z", shiftRecurrenceRule("FREQ=DAILY;UNTIL=20270131T210000Z", later))
        assertEquals("FREQ=MONTHLY;BYDAY=1MO", shiftRecurrenceRule("FREQ=MONTHLY;BYDAY=1MO", later))
        assertNull(shiftRecurrenceRule("FREQ=MONTHLY;BYDAY=1MO", nextDay))
        assertNull(shiftRecurrenceRule("FREQ=MONTHLY;BYMONTHDAY=4", nextDay))
    }

    @Test
    fun shiftsDatesInLists() {
        val later = shift("2027-01-04T10:00:00Z", "2027-01-05T10:30:00Z")
        assertEquals(
            "Europe/Berlin;20270112T113000,20270202T003000Z",
            "Europe/Berlin;20270111T110000,20270201T000000Z".shiftDates(later),
        )
    }

    @Test
    fun shiftsByTheClockOnTheWall() {
        // To the other side of the change to daylight saving time on 28 March: noon stays noon
        val shift = shift("2027-03-27T11:00:00Z", "2027-03-28T10:00:00Z")
        assertEquals(Instant.parse("2027-01-05T11:00:00Z"), shift.applyTo(Instant.parse("2027-01-04T11:00:00Z"), berlin))
        assertEquals(1, shift.days)
    }

    @Test
    fun questionOnTheWire() {
        val item = Uuid.parse("00112233-4455-6677-8899-aabbccddeeff")
        val packet = TimelineActionQuestion("Q", listOf("A" to null, "B" to "b")).toPebblePacket(item)
        val expected = ubyteArrayOf(0x12u) + item.toByteArray().toUByteArray() + ubyteArrayOf(
            0x10u, 1u, 2u,
            1u, 1u, 0u, 'Q'.code.toUByte(),
            200u, 2u, 1u, 1u, 1u, 0u, 'A'.code.toUByte(),
            201u, 2u, 2u, 1u, 1u, 0u, 'B'.code.toUByte(), 2u, 1u, 0u, 'b'.code.toUByte(),
        )
        // After the size and the endpoint
        assertContentEquals(expected, packet.serialize().drop(4).toUByteArray())
    }

    @Test
    fun tellsTheWatchTheLastDay() {
        fun end(pin: TimelinePin) = pin.content.actions.first().attributes.map { it.asAttribute() }.pickedTimes().single()
        assertEquals(start + 60.minutes, end(pin()))
        assertEquals(Instant.parse("2027-01-05T00:00:00Z"), end(pin(allDay = true)))
    }
}
