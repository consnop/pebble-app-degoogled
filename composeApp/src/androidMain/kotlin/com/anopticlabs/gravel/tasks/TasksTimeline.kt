package com.anopticlabs.gravel.tasks

import co.touchlab.kermit.Logger
import io.rebble.libpebblecommon.connection.Timeline
import io.rebble.libpebblecommon.database.entity.TimelinePin
import io.rebble.libpebblecommon.database.entity.buildTimelinePin
import io.rebble.libpebblecommon.packets.blobdb.TimelineIcon
import io.rebble.libpebblecommon.packets.blobdb.TimelineItem
import java.time.LocalDate
import java.time.ZoneId
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** [BaseAction.internalType][io.rebble.libpebblecommon.database.entity.BaseAction] of the action that completes a task. */
internal const val PIN_COMPLETE = "complete"

private const val MAX_PINS = 50
private const val PAST_DAYS = 1L // how far back Gravel keeps pins on the watch
private const val MAX_PIN_NOTES = 200

/** The watch takes the time of a pin for a whole day as if it were in UTC. */
internal fun pinTime(due: Int, zone: ZoneId): Instant =
    if (isAllDay(due)) Instant.fromEpochSeconds(dueDay(due) * 86_400) else Instant.fromEpochMilliseconds(dueMillis(due, zone))

/** Opens the watch app on the task's list: the launch code is the id of the list. */
internal fun pinOf(task: TaskRow, listName: String, zone: ZoneId): TimelinePin =
    buildTimelinePin(TASKS_REMOTE_UUID, pinTime(task.due, zone)) {
        backingId = "${task.id}"
        val allDay = isAllDay(task.due)
        // Only the calendar's layout says "All day", and it has no subtitle
        layout = if (allDay) TimelineItem.Layout.CalendarPin else TimelineItem.Layout.GenericPin
        flags { if (allDay) isAllDay() }
        attributes {
            tinyIcon { TimelineIcon.ScheduledEvent }
            title { shorten(task.title.ifBlank { "-" }, 60) }
            if (listName.isNotBlank()) {
                if (allDay) location { shorten(listName, 60) } else subtitle { shorten(listName, 60) }
            }
            if (task.notes.isNotBlank()) body { shorten(task.notes, MAX_PIN_NOTES) }
        }
        actions {
            action(TimelineItem.Action.Type.Generic, PIN_COMPLETE) { attributes { title { "Complete" } } }
            action(TimelineItem.Action.Type.OpenWatchapp) {
                attributes {
                    title { "Open Tasks" }
                    launchCode { task.listId.toUInt() }
                }
            }
        }
    }

/**
 * Keeps the open tasks with a due date in the watch's timeline while [wanted]. Without reminders:
 * Tasks.org has its own, which reach the watch as notifications.
 */
class TasksTimeline(
    private val store: TaskStore,
    private val timeline: Timeline,
    private val wanted: Flow<Boolean>,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val today: () -> LocalDate = LocalDate::now,
) {
    @OptIn(ExperimentalCoroutinesApi::class)
    fun start(scope: CoroutineScope): Job = scope.launch {
        wanted.flatMapLatest { on -> if (on) merge(changes(), everyFewHours()) else flowOf(false) }
            .conflate()
            .collect { on ->
                if (on) delay(SETTLE) // one change comes as several notifications
                sync(on)
            }
    }

    private fun changes(): Flow<Boolean> = flow {
        store.changes.retryWhen { _, _ -> delay(RETRY); true }.collect { emit(true) }
    }

    /** Yesterday's tasks go, and if the app was installed again its pins come back. */
    private fun everyFewHours(): Flow<Boolean> = flow {
        while (true) {
            emit(true)
            delay(REFRESH)
        }
    }

    private suspend fun sync(on: Boolean) {
        try {
            val pins = if (on) withContext(io) { pins() } else emptyList()
            timeline.syncPins(TASKS_REMOTE_UUID, pins)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.w(e) { "the timeline could not be updated" }
        }
    }

    private fun pins(): List<TimelinePin> {
        val names = store.lists().associate { it.id to it.title }
        val zone = ZoneId.systemDefault()
        return store.dueFrom(today().toEpochDay() - PAST_DAYS, MAX_PINS).map { pinOf(it, names[it.listId].orEmpty(), zone) }
    }

    private companion object {
        val logger = Logger.withTag("TasksTimeline")
        val SETTLE = 2.seconds
        val RETRY = 5.minutes
        val REFRESH = 6.hours
    }
}
