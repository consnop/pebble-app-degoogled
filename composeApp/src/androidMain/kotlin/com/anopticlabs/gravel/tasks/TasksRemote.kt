package com.anopticlabs.gravel.tasks

import co.touchlab.kermit.Logger
import com.anopticlabs.gravel.camera.asWatchInt
import com.anopticlabs.gravel.watchapp.NativeWatchApp
import com.anopticlabs.gravel.watchapp.NativeWatchAppLink
import io.rebble.libpebblecommon.database.entity.BaseAction
import io.rebble.libpebblecommon.database.entity.TimelinePin
import io.rebble.libpebblecommon.packets.blobdb.TimelineIcon
import io.rebble.libpebblecommon.services.appmessage.AppMessageDictionary
import io.rebble.libpebblecommon.services.blobdb.TimelineActionResult
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// The contract with the tasks watch app (apps/tasks in the consnop pebble workspace): its UUID,
// message keys (package.json), views (phone.h), error codes (strings.h) and item format (items.c).
val TASKS_REMOTE_UUID: Uuid = Uuid.parse("1c9da94b-ab03-43e2-83e1-38409d55d9b7")

internal object TasksKeys {
    /** Phone: it has begun to serve the app, which asks again for what is on screen. */
    const val READY = 1
    const val VIEW = 2
    const val LIST = 3
    const val COUNT = 4
    const val INDEX = 5
    const val DATA = 6
    const val DONE = 7
    const val MORE = 8
    const val ERROR = 9
    /** Watch: send the lists. */
    const val RELOAD = 10
    /** Watch: send the tasks of this list, and keep them up to date. */
    const val OPEN_LIST = 11
    const val TASK = 12
    const val FIELD = 13
    const val VALUE = 14
    const val GET_TEXT = 15
    const val TEXT = 16
    const val ADD_TASK = 17
    const val PARENT = 18
    const val REQUEST = 19
    const val TIME = 20
    /** Watch: whether the user wants tasks with a due date in the timeline. */
    const val TIMELINE = 21
}

/** What [TasksKeys.FIELD] says to change; [TasksKeys.VALUE] has the new value. Matches TaskField in items.h. */
internal object TaskField {
    const val DONE = 0
    const val PRIORITY = 1
    const val DUE = 2
    const val DELETED = 3
}

/** The ids of the lists across all others. Match LIST_* in phone.h. */
object SmartList {
    /** Due today or overdue. */
    const val TODAY = -1L
    const val HIGH_PRIORITY = -2L

    fun isSmart(listId: Long): Boolean = listId < 0
}

internal object TasksView {
    const val LISTS = 0
    const val OPEN = 1
    const val COMPLETED = 2
}

enum class TasksError(val code: Int) {
    UNKNOWN(0),
    NO_TASKS_APP(1),
    NO_PERMISSION(7),
    GONE(8),
    READ_ONLY(9),
}

class TasksException(val error: TasksError, cause: Throwable? = null) : Exception(error.name, cause)

data class TaskList(val id: Long, val title: String)

/** [completedAt] is 0 for an open task, [parentId] 0 for one that is no subtask, [due] as in [dueCode]. */
data class TaskRow(
    val id: Long,
    val parentId: Long,
    val title: String,
    val completedAt: Long = 0,
    val due: Int = NO_DUE,
    /** From 0 for none to [HIGH_PRIORITY]. */
    val priority: Int = 0,
    val notes: String = "",
    val listId: Long = 0,
    /** What undoing the completion of a repeating task has to put back; null for one that doesn't repeat. */
    val occurrence: TaskOccurrence? = null,
)

/** The dates of a repeating task, which completing it moves on to the next occurrence. */
data class TaskOccurrence(
    val dueDate: Long,
    val dueAllDay: Int,
    val startDate: Long,
    val startAllDay: Int,
    val recurrence: String,
)

internal const val HIGH_PRIORITY = 3

internal const val NO_DUE = 0
private const val DUE_SLOTS = 1441 // the whole day and each of its minutes

/**
 * When a task is due, as the watch handles it: independent of the time zone, and sorting by time. The
 * day counts from 1970-01-01; [minute] is that of the day, or null if the task is due all day. Matches due.h.
 */
internal fun dueCode(day: Long, minute: Int?): Int = (day * DUE_SLOTS).toInt() + if (minute == null) 0 else minute + 1

internal fun dueCode(millis: Long, allDay: Boolean, zone: ZoneId): Int {
    if (millis == 0L) return NO_DUE
    val time = Instant.ofEpochMilli(millis).atZone(zone)
    return dueCode(time.toLocalDate().toEpochDay(), if (allDay) null else time.hour * 60 + time.minute)
}

internal fun dueDay(due: Int): Long = (due / DUE_SLOTS).toLong()

internal fun isAllDay(due: Int): Boolean = due % DUE_SLOTS == 0

/** The moment the task is due, or that day begins. */
internal fun dueMillis(due: Int, zone: ZoneId): Long {
    if (due == NO_DUE) return 0
    val time = if (isAllDay(due)) LocalTime.MIDNIGHT else LocalTime.ofSecondOfDay((due % DUE_SLOTS - 1) * 60L)
    return LocalDate.ofEpochDay(dueDay(due)).atTime(time).atZone(zone).toInstant().toEpochMilli()
}

/** The phone's tasks. Every call may block; they fail with [TasksException]. List ids may be those of [SmartList]. */
interface TaskStore {
    /** Emits whenever tasks or lists changed, whoever changed them. Fails while the tasks can't be read. */
    val changes: Flow<Unit>

    /** The user's own lists. */
    fun lists(): List<TaskList>

    /** The open tasks of a list and all subtasks of these, in the order to show them. */
    fun openTasks(listId: Long): List<TaskRow>

    /** The tasks of a list that were completed last, latest first, and subtasks. */
    fun completedTasks(listId: Long): List<TaskRow>

    /** These tasks, as far as they still exist, with the tasks they belong to and all subtasks of those. */
    fun families(ids: Collection<Long>): List<TaskRow>

    /** These tasks, as far as they still exist, with all their subtasks. */
    fun withSubtasks(ids: Collection<Long>): List<TaskRow>

    /** Open tasks due on [day] (as in [dueCode]) or later, the next first; at most [limit]. */
    fun dueFrom(day: Long, limit: Int): List<TaskRow>

    fun task(id: Long): TaskRow?

    /** Completes or reopens a task; [restore] also puts a repeating one back to this occurrence. */
    fun setCompleted(id: Long, completed: Boolean, restore: TaskOccurrence? = null)

    /** [due] is as in [dueCode]. */
    fun setDue(id: Long, due: Int)

    fun setPriority(id: Long, priority: Int)

    /** Deletes a task with all its subtasks, if it still exists. */
    fun delete(id: Long)

    /** Returns the new task's id. In a list across all others it gets what makes it belong there. */
    fun add(listId: Long, parentId: Long, title: String): Long
}

/** Matches MAX_ITEMS in the watch app. */
internal const val MAX_ITEMS = 200

/** Bytes of a name; matches ITEM_NAME_BYTES in the watch app, less the terminator. */
internal const val MAX_NAME = 100

/** Bytes of items or text in a message; the watch app's inbox is 1200 bytes. */
internal const val MAX_DATA = 1000

private const val FLAG_DONE = 1
private const val FLAG_MORE = 2
private const val FLAG_REPEATS = 4
private const val PRIORITY_SHIFT = 4

/** One row on the watch. [parent] is the index of the row it belongs to, which comes first, or -1. */
internal data class WatchItem(
    val key: Int,
    val parent: Int,
    val done: Boolean,
    val title: String,
    val due: Int = NO_DUE,
    val priority: Int = 0,
    val repeats: Boolean = false,
    val hasNotes: Boolean = false,
)

/** At most [maxBytes] of UTF-8, not cutting a character in half; with an ellipsis if anything is missing. */
internal fun shorten(text: String, maxBytes: Int): String {
    val clean = text.trim()
    if (clean.encodeToByteArray().size <= maxBytes) return clean
    val result = StringBuilder()
    var bytes = 3 // the ellipsis
    var i = 0
    while (i < clean.length) {
        val point = clean.codePointAt(i)
        bytes += when {
            point < 0x80 -> 1
            point < 0x800 -> 2
            point < 0x10000 -> 3
            else -> 4
        }
        if (bytes > maxBytes) break
        result.appendCodePoint(point)
        i += Character.charCount(point)
    }
    return result.trim().toString() + "…"
}

internal fun pack(item: WatchItem): ByteArray {
    val short = shorten(item.title.replace(WHITESPACE, " "), MAX_NAME)
    val name = short.ifEmpty { "-" }.encodeToByteArray()
    val flags = (if (item.done) FLAG_DONE else 0) or
        (if (item.hasNotes || short != item.title.trim()) FLAG_MORE else 0) or
        (if (item.repeats) FLAG_REPEATS else 0) or
        (item.priority shl PRIORITY_SHIFT)
    return littleEndian(item.key) + littleEndian(item.due) +
        byteArrayOf(item.parent.toByte(), (item.parent shr 8).toByte(), flags.toByte(), name.size.toByte()) + name
}

private fun littleEndian(value: Int) = ByteArray(4) { (value shr (8 * it)).toByte() }

private val WHITESPACE = Regex("\\s+")

/** The messages that replace what the watch shows in [view] by [items]. Integers are 32 bits: the watch reads them so. */
internal fun itemMessages(view: Int, listKey: Int, items: List<WatchItem>, more: Boolean): List<AppMessageDictionary> = buildList {
    add(mapOf(TasksKeys.COUNT to items.size, TasksKeys.VIEW to view, TasksKeys.LIST to listKey))
    var chunk = ByteArray(0)
    var start = 0
    items.forEachIndexed { index, item ->
        val bytes = pack(item)
        if (chunk.isNotEmpty() && chunk.size + bytes.size > MAX_DATA) {
            add(mapOf(TasksKeys.INDEX to start, TasksKeys.DATA to chunk))
            chunk = ByteArray(0)
            start = index
        }
        chunk += bytes
    }
    if (chunk.isNotEmpty()) add(mapOf(TasksKeys.INDEX to start, TasksKeys.DATA to chunk))
    add(mapOf(TasksKeys.DONE to 1, TasksKeys.MORE to if (more) 1 else 0))
}

/** Puts every task right before its subtasks, keeping the order otherwise. One whose parent isn't here is a root. */
internal fun asTree(tasks: List<TaskRow>): List<WatchItem> {
    val rows = tasks.distinctBy { it.id }
    val ids = rows.mapTo(HashSet()) { it.id }
    val children = rows.groupBy { if (it.parentId in ids) it.parentId else 0L }
    val result = mutableListOf<WatchItem>()
    fun add(task: TaskRow, parent: Int) {
        val index = result.size
        result += WatchItem(
            key = task.id.toInt(),
            parent = parent,
            done = task.completedAt != 0L,
            title = task.title,
            due = task.due,
            priority = task.priority,
            repeats = task.occurrence != null,
            hasNotes = task.notes.isNotBlank(),
        )
        children[task.id].orEmpty().forEach { add(it, index) }
    }
    children[0L].orEmpty().forEach { add(it, -1) }
    return result
}

/** Due first and undated last, then the most urgent, then the oldest. */
internal val OPEN_ORDER: Comparator<TaskRow> =
    compareBy<TaskRow> { if (it.due == NO_DUE) Int.MAX_VALUE else it.due }.thenByDescending { it.priority }.thenBy { it.id }

/** Everything about a task that is text: its title, then its notes. */
private fun fullText(task: TaskRow): String =
    listOf(task.title, task.notes).map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n\n")

/**
 * The tasks watch app, run by Gravel itself: it shows and changes the tasks in [store]. When these
 * may not be read, [askForPermission] is called, and [permissionChanged] is to be called after that.
 * [timelineWanted] gets what the user chose on the watch about tasks in the timeline.
 */
class TasksRemote(
    private val store: TaskStore,
    private val askForPermission: () -> Unit,
    private val timelineWanted: (Boolean) -> Unit = {},
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : NativeWatchApp {
    override val appUuid: Uuid = TASKS_REMOTE_UUID

    private val permissionChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 1)

    // The watch sends a change or a new task again if the answer got lost, maybe with the connection.
    // So these outlive a session: a repeating task must not move on twice, nor a task be added twice.
    private val lastChanges = lruMap<Long, Pair<Long, Boolean>>()
    private val added = lruMap<Pair<Long, Long>, Long>()

    /** Repeating tasks completed on the watch, as they were before; for undoing that. */
    private val completedOccurrences = lruMap<Long, TaskRow>()

    fun permissionChanged() {
        permissionChanges.tryEmit(Unit)
    }

    override suspend fun run(link: NativeWatchAppLink) = coroutineScope {
        val events = Channel<Event>(Channel.UNLIMITED)
        launch { link.inbound.collect { events.send(Event.FromWatch(it)) } }
        launch { permissionChanges.collect { events.send(Event.PermissionChanged) } }
        launch {
            store.changes
                .retryWhen { _, _ -> delay(RETRY_CHANGES); true } // until Tasks.org is there and may be read
                .conflate()
                .collect {
                    delay(SETTLE) // one change comes as several notifications
                    events.send(Event.TasksChanged)
                }
        }
        val session = Session(link)
        session.send(mapOf(TasksKeys.READY to 1))
        for (event in events) session.handle(event)
    }

    private sealed interface Event {
        data class FromWatch(val data: AppMessageDictionary) : Event
        data object TasksChanged : Event
        data object PermissionChanged : Event
    }

    /** One run of the watch app. Handles one event at a time, so that messages don't mix. */
    private inner class Session(private val link: NativeWatchAppLink) {
        private var listsWanted = false
        private var view = TasksView.LISTS
        private var listId = 0L
        private var asked = false

        /** Tasks changed on the watch since the list was opened: they stay in it until it is left. */
        private val kept = LinkedHashMap<Long, TaskRow>()

        /** What the watch has, by view; the tasks only of the list that is open. */
        private val shown = HashMap<Int, List<AppMessageDictionary>>()

        suspend fun handle(event: Event) {
            when (event) {
                is Event.FromWatch -> onMessage(event.data)
                Event.TasksChanged -> refresh()
                Event.PermissionChanged -> refresh()
            }
        }

        /** Sends [data], again if the watch refuses it: it does while the app is starting. */
        suspend fun send(data: AppMessageDictionary): Boolean {
            repeat(ATTEMPTS) { attempt ->
                if (link.send(data)) return true
                delay(PAUSE * (attempt + 1))
            }
            logger.w { "the watch doesn't take message ${data.keys}" }
            return false
        }

        private suspend fun onMessage(data: AppMessageDictionary) {
            fun int(key: Int): Long = data[key].asWatchInt() ?: 0L
            when {
                TasksKeys.RELOAD in data -> {
                    listsWanted = true
                    asked = false // the user tries again
                    shown.remove(TasksView.LISTS)
                    showLists()
                }
                TasksKeys.OPEN_LIST in data -> {
                    view = if (int(TasksKeys.VIEW).toInt() == TasksView.COMPLETED) TasksView.COMPLETED else TasksView.OPEN
                    listId = int(TasksKeys.OPEN_LIST)
                    kept.clear()
                    shown.remove(view)
                    showTasks()
                    if (!listsWanted) { // the connection was lost while a list was open
                        listsWanted = true
                        showLists()
                    }
                }
                TasksKeys.TIMELINE in data -> timelineWanted(int(TasksKeys.TIMELINE) != 0L)
                TasksKeys.GET_TEXT in data -> {
                    val id = int(TasksKeys.GET_TEXT)
                    val task = attempt { store.task(id) }.getOrNull() ?: return
                    send(mapOf(TasksKeys.TASK to id.toInt(), TasksKeys.TEXT to shorten(fullText(task), MAX_DATA)))
                }
                TasksKeys.ADD_TASK in data -> {
                    val request = int(TasksKeys.REQUEST)
                    val title = (data[TasksKeys.ADD_TASK] as? String).orEmpty()
                    val result = attempt {
                        added.getOrPut(request to int(TasksKeys.TIME)) {
                            store.add(int(TasksKeys.LIST), int(TasksKeys.PARENT), title.trimEnd('\uFFFD').trim())
                        }
                    }
                    send(mapOf(TasksKeys.REQUEST to request.toInt()) + outcome(result) { TasksKeys.TASK to it.toInt() })
                    showTasks()
                }
                TasksKeys.TASK in data -> {
                    val id = int(TasksKeys.TASK)
                    val field = int(TasksKeys.FIELD).toInt()
                    val value = int(TasksKeys.VALUE).toInt()
                    val result = attempt {
                        when (field) {
                            TaskField.DONE -> return@attempt setDone(id, value != 0, int(TasksKeys.TIME))
                            TaskField.PRIORITY -> store.setPriority(id, value.coerceIn(0, HIGH_PRIORITY))
                            TaskField.DUE -> store.setDue(id, value)
                            TaskField.DELETED -> store.delete(id)
                            else -> throw TasksException(TasksError.UNKNOWN)
                        }
                        null
                    }
                    result.getOrNull()?.let { before ->
                        if (int(TasksKeys.LIST) == listId) kept.getOrPut(id) { before }
                    }
                    send(
                        mapOf(
                            TasksKeys.TASK to id.toInt(),
                            TasksKeys.LIST to int(TasksKeys.LIST).toInt(),
                            TasksKeys.FIELD to field,
                            TasksKeys.VALUE to value,
                        ) + outcome(result) { null },
                    )
                    showTasks()
                }
            }
        }

        private fun <T> outcome(result: Result<T>, success: (T) -> Pair<Int, Any>?): AppMessageDictionary =
            result.fold({ value -> listOfNotNull(success(value)).toMap() }, { mapOf(TasksKeys.ERROR to errorOf(it).code) })

        private suspend fun refresh() {
            if (view != TasksView.LISTS) showTasks()
            if (listsWanted) showLists()
        }

        private suspend fun showLists() = show(TasksView.LISTS, 0) {
            (SMART_LISTS + store.lists()).map { WatchItem(it.id.toInt(), -1, false, it.title) }
        }

        private suspend fun showTasks() {
            if (view == TasksView.LISTS) return
            show(view, listId.toInt()) { if (view == TasksView.OPEN) openItems() else completedItems() }
        }

        /** The tasks in [kept]. A list across all others shows them without the task they belong to. */
        private fun keptTasks(): List<TaskRow> =
            if (SmartList.isSmart(listId)) store.withSubtasks(kept.keys) else store.families(kept.keys)

        private fun openItems(): List<WatchItem> {
            val changed = keptTasks().map { task ->
                // A repeating task is open again, for its next occurrence; here it stays as the one completed
                completedOccurrences[task.id]?.takeIf { task.completedAt == 0L }?.copy(completedAt = 1) ?: task
            }
            return asTree((changed + store.openTasks(listId)).distinctBy { it.id }.sortedWith(OPEN_ORDER))
        }

        private fun completedItems(): List<WatchItem> {
            val tasks = (keptTasks() + store.completedTasks(listId)).distinctBy { it.id }
            // A task that was reopened keeps its place
            return asTree(tasks.sortedByDescending { kept[it.id]?.completedAt ?: it.completedAt })
        }

        private suspend fun show(view: Int, listKey: Int, items: () -> List<WatchItem>) {
            val messages = attempt {
                val all = items()
                itemMessages(view, listKey, all.take(MAX_ITEMS), all.size > MAX_ITEMS)
            }.getOrElse { failure ->
                shown.remove(view)
                val error = errorOf(failure)
                send(mapOf(TasksKeys.ERROR to error.code, TasksKeys.VIEW to view, TasksKeys.LIST to listKey))
                if (error == TasksError.NO_PERMISSION && !asked) {
                    asked = true
                    askForPermission()
                }
                return
            }
            if (sameMessages(shown[view], messages)) return
            // The watch only takes complete transfers: if one message is lost, it keeps what it had
            if (messages.all { send(it) }) shown[view] = messages else shown.remove(view)
        }
    }

    /** "Complete" on a task in the timeline, see [TasksTimeline]. */
    override suspend fun onPinAction(pin: TimelinePin, action: BaseAction): TimelineActionResult? {
        val id = pin.backingId?.toLongOrNull()
        if (action.internalType != PIN_COMPLETE || id == null) return null
        val done = attempt {
            val task = store.task(id) ?: throw TasksException(TasksError.GONE)
            // A repeating task that has moved on since isn't the one the user saw
            if (task.completedAt == 0L && pinTime(task.due, ZoneId.systemDefault()) != pin.content.timestamp.instant) {
                throw TasksException(TasksError.GONE)
            }
            if (task.completedAt == 0L) store.setCompleted(id, true)
        }.isSuccess
        return TimelineActionResult(
            success = done,
            icon = if (done) TimelineIcon.GenericConfirmation else TimelineIcon.ResultFailed,
            title = if (done) "Completed" else "Not saved",
        )
    }

    /** Completes or reopens a task unless this very change was made already. Returns the task as it was before. */
    private fun setDone(id: Long, done: Boolean, time: Long): TaskRow? {
        if (lastChanges[id] == time to done) return null
        val before = store.task(id) ?: throw TasksException(TasksError.GONE)
        if (done) {
            if (before.completedAt == 0L) store.setCompleted(id, true)
            if (before.occurrence != null) completedOccurrences[id] = before
        } else {
            val occurrence = completedOccurrences[id]?.occurrence
            if (before.completedAt != 0L || occurrence != null) store.setCompleted(id, false, occurrence)
            completedOccurrences.remove(id)
        }
        lastChanges[id] = time to done
        return before
    }

    private suspend fun <T> attempt(block: () -> T): Result<T> = try {
        Result.success(withContext(io) { block() })
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.w(e) { "the tasks could not be read or changed" }
        Result.failure(e)
    }

    private companion object {
        val logger = Logger.withTag("TasksRemote")
        const val ATTEMPTS = 4
        val PAUSE = 300.milliseconds
        val SETTLE = 300.milliseconds
        val RETRY_CHANGES = 2000.milliseconds

        /** The watch names them in its own language. */
        val SMART_LISTS = listOf(TaskList(SmartList.TODAY, "Today"), TaskList(SmartList.HIGH_PRIORITY, "High priority"))
    }
}

private fun errorOf(failure: Throwable): TasksError = (failure as? TasksException)?.error ?: TasksError.UNKNOWN

private fun sameMessages(a: List<AppMessageDictionary>?, b: List<AppMessageDictionary>): Boolean =
    a != null && a.size == b.size && a.zip(b).all { (x, y) ->
        x.keys == y.keys && x.all { (key, value) ->
            val other = y[key]
            if (value is ByteArray && other is ByteArray) value.contentEquals(other) else value == other
        }
    }

private fun <K, V> lruMap(): MutableMap<K, V> = object : LinkedHashMap<K, V>(16, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>?): Boolean = size > 100
}
