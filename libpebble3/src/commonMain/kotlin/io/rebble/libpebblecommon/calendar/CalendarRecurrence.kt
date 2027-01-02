package io.rebble.libpebblecommon.calendar

import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.daysUntil
import kotlinx.datetime.number
import kotlinx.datetime.plus
import kotlinx.datetime.toInstant
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * How far to move a repeating event, by the clock on the wall: across a daylight saving change, the
 * same time on another day isn't a multiple of 24 hours away.
 */
internal class WallClockShift(val days: Int, private val duration: Duration) {
    fun applyTo(time: LocalDateTime): LocalDateTime =
        (time.toInstant(TimeZone.UTC) + duration).toLocalDateTime(TimeZone.UTC)

    fun applyTo(date: LocalDate): LocalDate = date.plus(days, DateTimeUnit.DAY)

    fun applyTo(time: Instant, timeZone: TimeZone): Instant =
        applyTo(time.toLocalDateTime(timeZone)).toInstant(timeZone)

    companion object {
        fun between(from: Instant, to: Instant, timeZone: TimeZone): WallClockShift {
            val localFrom = from.toLocalDateTime(timeZone)
            val localTo = to.toLocalDateTime(timeZone)
            return WallClockShift(
                days = localFrom.date.daysUntil(localTo.date),
                duration = localTo.toInstant(TimeZone.UTC) - localFrom.toInstant(TimeZone.UTC),
            )
        }
    }
}

private val DATE_OR_TIME = Regex("""(?<!\d)(\d{4})(\d{2})(\d{2})(?:T(\d{2})(\d{2})(\d{2}))?(?!\d)""")

/** Moves the dates and times in an iCalendar list, such as the value of EXDATE. */
internal fun String.shiftDates(shift: WallClockShift): String = DATE_OR_TIME.replace(this) { match ->
    val (year, month, day, hour, minute, second) = match.destructured
    val date = LocalDate(year.toInt(), month.toInt(), day.toInt())
    if (hour.isEmpty()) {
        shift.applyTo(date).basicFormat()
    } else {
        val time = shift.applyTo(LocalDateTime(date, LocalTime(hour.toInt(), minute.toInt(), second.toInt())))
        "${time.date.basicFormat()}T${time.hour.padded()}${time.minute.padded()}${time.second.padded()}"
    }
}

private fun Int.padded(length: Int = 2) = toString().padStart(length, '0')
private fun LocalDate.basicFormat() = "${year.padded(4)}${month.number.padded()}${day.padded()}"

private val WEEKDAYS = listOf("MO", "TU", "WE", "TH", "FR", "SA", "SU")

/**
 * The rule for the moved event, or null if there's no telling what it would be, such as for an event
 * on Mondays and Thursdays of which the Monday moves to a Tuesday.
 */
internal fun shiftRecurrenceRule(rule: String, shift: WallClockShift): String? {
    val parts = rule.trim().split(';').filter { it.isNotEmpty() }
    val frequency = parts.firstOrNull { it.startsWith("FREQ=") }?.substringAfter('=')
    val shifted = parts.map { part ->
        val name = part.substringBefore('=')
        val value = part.substringAfter('=')
        when {
            name == "UNTIL" -> "UNTIL=${value.shiftDates(shift)}"
            shift.days == 0 || !name.startsWith("BY") -> part
            name == "BYDAY" && frequency == "WEEKLY" && value in WEEKDAYS ->
                "BYDAY=${WEEKDAYS[(WEEKDAYS.indexOf(value) + shift.days).mod(WEEKDAYS.size)]}"
            else -> return null
        }
    }
    return shifted.joinToString(";")
}
