package io.rebble.libpebblecommon.calendar

import io.rebble.libpebblecommon.database.entity.CalendarEntity
import io.rebble.libpebblecommon.packets.blobdb.TimelineAttribute
import io.rebble.libpebblecommon.packets.blobdb.TimelineItem
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource
import kotlin.uuid.Uuid

class CalendarChangeTest {
    private val time = TestTimeSource()
    private val press = SecondPress(time)
    private val pin = Uuid.random()

    @Test
    fun secondPressConfirmsOnce() {
        assertFalse(press.isSecond(pin))
        time += 10.seconds
        assertTrue(press.isSecond(pin))
        assertFalse(press.isSecond(pin))
    }

    @Test
    fun latePressAsksAgain() {
        assertFalse(press.isSecond(pin))
        time += 31.seconds
        assertFalse(press.isSecond(pin))
        assertTrue(press.isSecond(pin))
    }

    @Test
    fun anotherPinAsksAgain() {
        assertFalse(press.isSecond(pin))
        assertFalse(press.isSecond(Uuid.random()))
        assertFalse(press.isSecond(pin))
    }

    private fun actions(canModify: Boolean, supportsActions: Boolean = true, attendees: List<EventAttendee> = emptyList()): List<String?> {
        val start = Instant.parse("2027-01-04T10:00:00Z")
        val event = CalendarEvent(
            id = "1", calendarId = "2", title = "Dentist", description = "", location = null,
            startTime = start, endTime = start + 1.hours, allDay = false, attendees = attendees,
            recurs = false, reminders = emptyList(), availability = CalendarEvent.Availability.Busy,
            status = CalendarEvent.Status.Confirmed, baseEventId = "3", canModify = canModify,
        )
        val calendar = CalendarEntity(
            platformId = "2", name = "Home", ownerName = "me", ownerId = "me", color = 0,
            enabled = true, syncEvents = true, visible = true,
        )
        return event.toTimelinePin(calendar, supportsActions).content.actions.map { it.internalType }
    }

    @Test
    fun onlyEventsInWritableCalendarsCanBeChanged() {
        assertEquals(
            listOf<String?>(CalendarPinInternalType.MOVE, CalendarPinInternalType.DELETE),
            actions(canModify = true),
        )
        assertEquals(emptyList(), actions(canModify = false))
        assertEquals(emptyList(), actions(canModify = true, supportsActions = false))
    }

    @Test
    fun othersEventsCannotBeMoved() {
        fun me(isOrganizer: Boolean) = listOf(
            EventAttendee(
                name = "Me", email = "me", role = null, isOrganizer = isOrganizer,
                isCurrentUser = true, attendanceStatus = EventAttendee.AttendanceStatus.Accepted,
            ),
        )
        val mine = actions(canModify = true, attendees = me(isOrganizer = true))
        val theirs = actions(canModify = true, attendees = me(isOrganizer = false))
        assertTrue(CalendarPinInternalType.MOVE in mine)
        assertFalse(CalendarPinInternalType.MOVE in theirs)
        assertTrue(CalendarPinInternalType.DELETE in theirs)
    }

    @Test
    fun readsThePickedStart() {
        val picked = Instant.parse("2027-01-05T13:30:00Z")
        val seconds = picked.epochSeconds
        val content = UByteArray(4) { (seconds shr (8 * it)).toUByte() }
        val attribute = TimelineItem.Attribute(TimelineAttribute.Timestamp.id, content)
        assertEquals(picked, listOf(attribute).pickedStart())
        assertNull(emptyList<TimelineItem.Attribute>().pickedStart())
    }

    @Test
    fun allDayEventsStartAtMidnightUtcOfTheLocalDate() {
        val berlin = TimeZone.of("Europe/Berlin")
        // Midnight of the 5th in Berlin, still the 4th in UTC
        val picked = Instant.parse("2027-01-04T23:00:00Z")
        assertEquals(Instant.parse("2027-01-05T00:00:00Z"), picked.asEventStart(true, berlin))
        assertEquals(picked, picked.asEventStart(false, berlin))
    }
}
