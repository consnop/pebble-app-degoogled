package com.anopticlabs.gravel.events

import co.touchlab.kermit.Logger
import com.anopticlabs.gravel.camera.asWatchInt
import com.anopticlabs.gravel.watchapp.NativeWatchApp
import com.anopticlabs.gravel.watchapp.NativeWatchAppLink
import io.rebble.libpebblecommon.services.appmessage.AppMessageDictionary
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

// The contract with the "New event" watch app (apps/newevent in the consnop pebble workspace): its
// UUID, message keys (package.json), Repeat (phone.h) and error codes (phone.c).
val NEW_EVENT_UUID: Uuid = Uuid.parse("018205ec-10f8-49d7-9b22-f7b5cf06cc7d")

internal object NewEventKeys {
    /** Watch: it has started, and wants to know the calendars. */
    const val HELLO = 1
    /** Phone: the calendars, each a line with its id, a tab and its name. */
    const val CALENDARS = 2
    const val ERROR = 3
    /** Watch: which event this is, to tell a repeated message from another event. Phone: which one it answers. */
    const val REQUEST = 4
    const val TITLE = 5
    const val PLACE = 6
    /** Days count from 1970-01-01, times in minutes from midnight, all by the clock on the wall. */
    const val FIRST_DAY = 7
    const val START = 8
    const val LAST_DAY = 9
    const val END = 10
    const val ALL_DAY = 11
    /** Minutes before the start, or -1. */
    const val REMINDER = 12
    const val REPEAT = 13
    /** The last day a repeating event may begin on, or 0. */
    const val UNTIL = 14
    const val CALENDAR = 15
    const val SAVED = 16
}

enum class NewEventError(val code: Int) {
    UNKNOWN(0),
    NO_PERMISSION(1),
    NO_CALENDAR(2),
    ENDS_BEFORE_START(3),
}

class NewEventException(val error: NewEventError, cause: Throwable? = null) : Exception(error.name, cause)

data class EventCalendar(val id: Long, val name: String)

/** What the calendar gets. Times are in milliseconds; those of an all-day event are midnights UTC. */
data class EventToAdd(
    /** Null for the first of [EventStore.calendars]. */
    val calendarId: Long?,
    val title: String,
    val place: String,
    val start: Long,
    val end: Long,
    val allDay: Boolean,
    val timeZone: String,
    val reminder: Int?,
    val rule: String?,
)

/** The phone's calendars. Every call may block; they fail with [NewEventException]. */
interface EventStore {
    /** Those that take new events, the best default first. */
    fun calendars(): List<EventCalendar>
    fun add(event: EventToAdd)
}

private val RULES = listOf(
    null, "FREQ=DAILY", "FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR", "FREQ=WEEKLY", "FREQ=WEEKLY;INTERVAL=2", "FREQ=MONTHLY", "FREQ=YEARLY",
)

internal fun readEvent(data: AppMessageDictionary, zone: ZoneId): EventToAdd {
    fun int(key: Int): Long = data[key].asWatchInt() ?: 0L
    fun text(key: Int): String = (data[key] as? String).orEmpty().trimEnd('\uFFFD').trim()
    val allDay = int(NewEventKeys.ALL_DAY) != 0L
    val firstDay = LocalDate.ofEpochDay(int(NewEventKeys.FIRST_DAY))
    val lastDay = LocalDate.ofEpochDay(int(NewEventKeys.LAST_DAY))
    fun moment(day: LocalDate, minute: Long): Long =
        day.atTime(LocalTime.ofSecondOfDay(minute * 60)).atZone(zone).toInstant().toEpochMilli()
    fun midnightUtc(day: LocalDate): Long = day.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    val start = if (allDay) midnightUtc(firstDay) else moment(firstDay, int(NewEventKeys.START))
    val end = if (allDay) midnightUtc(lastDay.plusDays(1)) else moment(lastDay, int(NewEventKeys.END))
    if (end < start || (allDay && end == start)) throw NewEventException(NewEventError.ENDS_BEFORE_START)
    val until = int(NewEventKeys.UNTIL).takeIf { it != 0L }?.let { LocalDate.ofEpochDay(it) }?.let { day ->
        if (allDay) {
            day.format(DateTimeFormatter.BASIC_ISO_DATE)
        } else {
            day.atTime(LocalTime.of(23, 59, 59)).atZone(zone).withZoneSameInstant(ZoneOffset.UTC)
                .format(DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'"))
        }
    }
    val rule = RULES.getOrNull(int(NewEventKeys.REPEAT).toInt())
    return EventToAdd(
        calendarId = int(NewEventKeys.CALENDAR).takeIf { it != 0L },
        title = text(NewEventKeys.TITLE),
        place = text(NewEventKeys.PLACE),
        start = start,
        end = end,
        allDay = allDay,
        timeZone = if (allDay) "UTC" else zone.id,
        reminder = int(NewEventKeys.REMINDER).toInt().takeIf { it >= 0 },
        rule = rule?.let { if (until == null) it else "$it;UNTIL=$until" },
    )
}

/** The calendars as the watch wants them, as many as fit into its inbox. */
internal fun calendarLines(calendars: List<EventCalendar>): String {
    val lines = StringBuilder()
    var size = 0
    for (calendar in calendars.take(MAX_CALENDARS)) {
        // The watch keeps 31 bytes of a name, and must not cut a character in two
        var name = calendar.name.replace(Regex("\\s+"), " ").trim()
        while (name.encodeToByteArray().size > MAX_NAME) {
            name = name.dropLast(if (name.length > 1 && name[name.length - 2].isHighSurrogate()) 2 else 1)
        }
        val line = "${calendar.id}\t$name\n"
        size += line.encodeToByteArray().size
        if (size > MAX_LINES) break
        lines.append(line)
    }
    return lines.toString()
}

private const val MAX_CALENDARS = 20
private const val MAX_NAME = 31
private const val MAX_LINES = 900

/** The "New event" watch app, run by Gravel itself: it adds events to a calendar in [store]. */
class NewEventRemote(
    private val store: EventStore,
    private val zone: () -> ZoneId = { ZoneId.systemDefault() },
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : NativeWatchApp {
    override val appUuid: Uuid = NEW_EVENT_UUID

    // The watch sends an event again if the answer got lost, maybe with the connection: so this outlives a session
    private val added = object : LinkedHashMap<Long, Unit>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Unit>) = size > 20
    }

    override suspend fun run(link: NativeWatchAppLink) {
        link.inbound.collect { data ->
            val answer: AppMessageDictionary = if (NewEventKeys.REQUEST in data) {
                val request = data[NewEventKeys.REQUEST].asWatchInt() ?: 0L
                mapOf(NewEventKeys.REQUEST to request.toInt()) + attempt {
                    if (request !in added) {
                        store.add(readEvent(data, zone()))
                        added[request] = Unit
                    }
                    NewEventKeys.SAVED to 1
                }
            } else {
                mapOf(
                    attempt {
                        val calendars = store.calendars().ifEmpty { throw NewEventException(NewEventError.NO_CALENDAR) }
                        NewEventKeys.CALENDARS to calendarLines(calendars)
                    },
                )
            }
            send(link, answer)
        }
    }

    private suspend fun attempt(block: () -> Pair<Int, Any>): Pair<Int, Any> = withContext(io) {
        try {
            block()
        } catch (e: NewEventException) {
            logger.w(e) { "the watch's event" }
            NewEventKeys.ERROR to e.error.code
        } catch (e: RuntimeException) {
            logger.w(e) { "the watch's event" }
            NewEventKeys.ERROR to NewEventError.UNKNOWN.code
        }
    }

    /** Again if the watch refuses it: it does while the app is starting. */
    private suspend fun send(link: NativeWatchAppLink, data: AppMessageDictionary) {
        repeat(3) { attempt ->
            if (link.send(data)) return
            delay(300.milliseconds * (attempt + 1))
        }
        logger.w { "the watch doesn't take message ${data.keys}" }
    }

    private companion object {
        val logger = Logger.withTag("NewEventRemote")
    }
}
