package com.anopticlabs.gravel.events

import com.anopticlabs.gravel.watchapp.NativeWatchAppLink
import io.rebble.libpebblecommon.services.appmessage.AppMessageDictionary
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class NewEventRemoteTest {
    private val berlin = ZoneId.of("Europe/Berlin")

    private fun event(vararg changes: Pair<Int, Any>): AppMessageDictionary = mapOf<Int, Any>(
        NewEventKeys.REQUEST to 77,
        NewEventKeys.TITLE to "Dentist",
        NewEventKeys.PLACE to "",
        NewEventKeys.FIRST_DAY to day("2027-01-04"),
        NewEventKeys.LAST_DAY to day("2027-01-04"),
        NewEventKeys.START to 14 * 60,
        NewEventKeys.END to 15 * 60 + 30,
        NewEventKeys.ALL_DAY to 0,
        NewEventKeys.REMINDER to 15,
        NewEventKeys.REPEAT to 0,
        NewEventKeys.UNTIL to 0,
        NewEventKeys.CALENDAR to 4,
    ) + changes

    private fun day(date: String) = LocalDate.parse(date).toEpochDay().toInt()
    private fun millis(time: String) = Instant.parse(time).toEpochMilli()
    private fun read(vararg changes: Pair<Int, Any>) = readEvent(event(*changes), berlin)

    private class FakeStore : EventStore {
        var error: NewEventError? = null
        var calendars = listOf(EventCalendar(4, "Home"), EventCalendar(7, "University"))
        val events = mutableListOf<EventToAdd>()
        override fun calendars(): List<EventCalendar> = error?.let { throw NewEventException(it) } ?: calendars
        override fun add(event: EventToAdd) {
            error?.let { throw NewEventException(it) }
            events += event
        }
    }

    private class FakeLink : NativeWatchAppLink {
        val fromWatch = Channel<AppMessageDictionary>(Channel.UNLIMITED)
        val sent = mutableListOf<AppMessageDictionary>()
        override val inbound = fromWatch.receiveAsFlow()
        override suspend fun send(data: AppMessageDictionary): Boolean = sent.add(data)
    }

    private val store = FakeStore()
    private val link = FakeLink()

    private fun TestScope.start() {
        val remote = NewEventRemote(store, { berlin }, StandardTestDispatcher(testScheduler))
        backgroundScope.launch { remote.run(link) }
        runCurrent()
    }

    private fun TestScope.watch(data: AppMessageDictionary): AppMessageDictionary {
        link.fromWatch.trySend(data)
        runCurrent()
        return link.sent.last()
    }

    @Test
    fun readsATimedEvent() {
        val event = read()
        assertEquals(millis("2027-01-04T13:00:00Z"), event.start)
        assertEquals(millis("2027-01-04T14:30:00Z"), event.end)
        assertEquals("Europe/Berlin", event.timeZone)
        assertEquals(15, event.reminder)
        assertEquals(4L, event.calendarId)
        assertNull(event.rule)
        assertNull(read(NewEventKeys.REMINDER to -1).reminder)
        assertNull(read(NewEventKeys.CALENDAR to 0).calendarId)
    }

    @Test
    fun anAllDayEventEndsAfterItsLastDay() {
        val event = read(NewEventKeys.ALL_DAY to 1, NewEventKeys.LAST_DAY to day("2027-01-06"))
        assertEquals(millis("2027-01-04T00:00:00Z"), event.start)
        assertEquals(millis("2027-01-07T00:00:00Z"), event.end)
        assertEquals("UTC", event.timeZone)
    }

    @Test
    fun repeatsUntilADay() {
        assertEquals("FREQ=WEEKLY", read(NewEventKeys.REPEAT to 3).rule)
        val until = NewEventKeys.UNTIL to day("2027-07-01")
        assertEquals("FREQ=MONTHLY;UNTIL=20270701T215959Z", read(NewEventKeys.REPEAT to 5, until).rule)
        assertEquals("FREQ=DAILY;UNTIL=20270701", read(NewEventKeys.REPEAT to 1, until, NewEventKeys.ALL_DAY to 1).rule)
    }

    @Test
    fun sendsTheCalendars() = runTest {
        start()
        assertEquals(mapOf<Int, Any>(NewEventKeys.CALENDARS to "4\tHome\n7\tUniversity\n"), watch(mapOf(NewEventKeys.HELLO to 1)))
        store.calendars = emptyList()
        assertEquals(mapOf<Int, Any>(NewEventKeys.ERROR to 2), watch(mapOf(NewEventKeys.HELLO to 1)))
    }

    @Test
    fun aRepeatedMessageAddsNoSecondEvent() = runTest {
        start()
        val saved = mapOf<Int, Any>(NewEventKeys.REQUEST to 77, NewEventKeys.SAVED to 1)
        assertEquals(saved, watch(event()))
        assertEquals(saved, watch(event()))
        assertEquals(1, store.events.size)
        watch(event(NewEventKeys.REQUEST to 78))
        assertEquals(2, store.events.size)
    }

    @Test
    fun tellsWhyAnEventWasNotSavedAndTakesItAgain() = runTest {
        start()
        store.error = NewEventError.NO_PERMISSION
        assertEquals(mapOf<Int, Any>(NewEventKeys.REQUEST to 77, NewEventKeys.ERROR to 1), watch(event()))
        store.error = null
        assertEquals(3, watch(event(NewEventKeys.END to 60))[NewEventKeys.ERROR])
        assertEquals(1, watch(event())[NewEventKeys.SAVED])
        assertEquals("Dentist", store.events.single().title)
    }

    @Test
    fun longCalendarNamesFit() {
        val lines = calendarLines(List(40) { EventCalendar(it.toLong(), "Ä\n\t".repeat(30)) })
        assertTrue(lines.encodeToByteArray().size <= 900)
        assertTrue(lines.lines().filter { it.isNotEmpty() }.all { it.substringAfter('\t').encodeToByteArray().size <= 31 })
        assertTrue('\uFFFD' !in lines)
    }
}
