package com.anopticlabs.gravel.events

import android.content.ContentProviderOperation
import android.content.ContentResolver
import android.content.OperationApplicationException
import android.os.RemoteException
import android.provider.CalendarContract
import android.provider.CalendarContract.Calendars
import android.provider.CalendarContract.Events
import android.provider.CalendarContract.Reminders

/** The calendars of Android's calendar provider, which DAVx5 and others sync. */
class PhoneCalendarStore(private val resolver: ContentResolver) : EventStore {
    override fun calendars(): List<EventCalendar> = calling {
        buildList {
            resolver.query(
                Calendars.CONTENT_URI,
                arrayOf(Calendars._ID, Calendars.CALENDAR_DISPLAY_NAME, Calendars.VISIBLE, Calendars.ACCOUNT_TYPE),
                "${Calendars.CALENDAR_ACCESS_LEVEL} >= ? AND ${Calendars.SYNC_EVENTS} != 0",
                arrayOf("${Calendars.CAL_ACCESS_CONTRIBUTOR}"),
                null,
            )?.use {
                while (it.moveToNext()) {
                    // Hidden ones and those only on this phone are unlikely to be meant
                    val rank = (if (it.getInt(2) == 0) 2 else 0) + if (it.getString(3) == CalendarContract.ACCOUNT_TYPE_LOCAL) 1 else 0
                    add(rank to EventCalendar(it.getLong(0), it.getString(1).orEmpty()))
                }
            }
        }.sortedWith(compareBy({ it.first }, { it.second.name.lowercase() })).map { it.second }
    }

    override fun add(event: EventToAdd) {
        val calendarId = event.calendarId
            ?: calendars().firstOrNull()?.id
            ?: throw NewEventException(NewEventError.NO_CALENDAR)
        val insert = ContentProviderOperation.newInsert(Events.CONTENT_URI)
            .withValue(Events.CALENDAR_ID, calendarId)
            .withValue(Events.TITLE, event.title)
            .withValue(Events.DTSTART, event.start)
            .withValue(Events.EVENT_TIMEZONE, event.timeZone)
            .withValue(Events.ALL_DAY, if (event.allDay) 1 else 0)
        if (event.place.isNotEmpty()) insert.withValue(Events.EVENT_LOCATION, event.place)
        if (event.rule == null) {
            insert.withValue(Events.DTEND, event.end)
        } else {
            // A repeating event has a duration in place of an end
            val seconds = (event.end - event.start) / 1000
            insert.withValue(Events.RRULE, event.rule)
                .withValue(Events.DURATION, if (event.allDay) "P${seconds / SECONDS_PER_DAY}D" else "P${seconds}S")
        }
        val operations = arrayListOf(insert.build())
        event.reminder?.let {
            operations += ContentProviderOperation.newInsert(Reminders.CONTENT_URI)
                .withValueBackReference(Reminders.EVENT_ID, 0)
                .withValue(Reminders.MINUTES, it)
                .withValue(Reminders.METHOD, Reminders.METHOD_ALERT)
                .build()
        }
        calling { resolver.applyBatch(CalendarContract.AUTHORITY, operations) }
    }

    private inline fun <T> calling(block: () -> T): T = try {
        block()
    } catch (e: SecurityException) {
        throw NewEventException(NewEventError.NO_PERMISSION, e)
    } catch (e: OperationApplicationException) {
        throw NewEventException(NewEventError.UNKNOWN, e)
    } catch (e: RemoteException) {
        throw NewEventException(NewEventError.UNKNOWN, e)
    }

    private companion object {
        const val SECONDS_PER_DAY = 24 * 60 * 60
    }
}
