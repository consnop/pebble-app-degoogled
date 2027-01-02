package com.anopticlabs.gravel.tasks

import com.anopticlabs.gravel.watchapp.NativeWatchAppLink
import io.rebble.libpebblecommon.services.appmessage.AppMessageDictionary
import io.rebble.libpebblecommon.connection.Timeline
import io.rebble.libpebblecommon.database.entity.TimelinePin
import io.rebble.libpebblecommon.packets.blobdb.TimelineItem
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.TestResult
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

class TasksRemoteTest {
    private class FakeLink : NativeWatchAppLink {
        val fromWatch = Channel<AppMessageDictionary>(Channel.UNLIMITED)
        val sent = mutableListOf<AppMessageDictionary>()
        override val inbound: Flow<AppMessageDictionary> = fromWatch.receiveAsFlow()
        override suspend fun send(data: AppMessageDictionary): Boolean {
            sent += data
            return true
        }

        /** The rows of the last transfer of [view], as (key, parent, done, title); null if there was none. */
        fun rows(view: Int): List<WatchItem>? {
            val start = sent.indexOfLast { it[TasksKeys.COUNT] != null && it[TasksKeys.VIEW] == view }
            if (start < 0) return null
            val data = sent.drop(start + 1).takeWhile { TasksKeys.DATA in it }
                .fold(ByteArray(0)) { all, message -> all + message[TasksKeys.DATA] as ByteArray }
            val rows = mutableListOf<WatchItem>()
            var at = 0
            while (at < data.size) {
                fun byte(i: Int) = data[at + i].toInt() and 255
                fun int(i: Int) = byte(i) or (byte(i + 1) shl 8) or (byte(i + 2) shl 16) or (byte(i + 3) shl 24)
                val length = byte(11)
                rows += WatchItem(
                    key = int(0),
                    parent = (byte(8) or (byte(9) shl 8)).toShort().toInt(),
                    done = byte(10) and 1 != 0,
                    title = data.decodeToString(at + 12, at + 12 + length),
                    due = int(4),
                    priority = byte(10) shr 4,
                    repeats = byte(10) and 4 != 0,
                    hasNotes = byte(10) and 2 != 0,
                )
                at += 12 + length
            }
            return rows
        }
    }

    private class FakeStore : TaskStore {
        override val changes = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
        val rows = LinkedHashMap<Long, TaskRow>()
        var failure: TasksError? = null
        var completions = 0

        private fun check() = failure?.let { throw TasksException(it) }
        private fun subtree(roots: List<TaskRow>): List<TaskRow> =
            roots + roots.flatMap { root -> subtree(rows.values.filter { it.parentId == root.id }) }

        override fun lists(): List<TaskList> {
            check()
            return listOf(TaskList(1, "Home"), TaskList(2, "Work"))
        }

        override fun openTasks(listId: Long): List<TaskRow> {
            check()
            val open = rows.values.filter { it.completedAt == 0L }
            return subtree(
                when (listId) {
                    SmartList.TODAY -> open.filter { it.due != NO_DUE }
                    SmartList.HIGH_PRIORITY -> open.filter { it.priority == HIGH_PRIORITY }
                    else -> open.filter { it.parentId == 0L }
                },
            )
        }

        override fun completedTasks(listId: Long) = subtree(rows.values.filter { it.parentId == 0L && it.completedAt != 0L })
        override fun families(ids: Collection<Long>) =
            subtree(ids.mapNotNull { rows[it] }.map { rows[it.parentId] ?: it }.distinct())
        override fun withSubtasks(ids: Collection<Long>) = subtree(ids.mapNotNull { rows[it] })
        override fun dueFrom(day: Long, limit: Int) =
            rows.values.filter { it.completedAt == 0L && it.due >= dueCode(day, null) }.sortedBy { it.due }.take(limit)
        override fun task(id: Long) = rows[id]

        override fun setDue(id: Long, due: Int) {
            check()
            rows[id] = rows.getValue(id).copy(due = due)
        }

        override fun setPriority(id: Long, priority: Int) {
            check()
            rows[id] = rows.getValue(id).copy(priority = priority)
        }

        override fun delete(id: Long) {
            check()
            rows.keys.removeAll(subtree(listOfNotNull(rows[id])).map { it.id }.toSet())
        }

        override fun setCompleted(id: Long, completed: Boolean, restore: TaskOccurrence?) {
            check()
            val task = rows.getValue(id)
            if (completed) completions++
            rows[id] = when {
                restore != null -> task.copy(completedAt = 0, due = restore.dueDate.toInt(), occurrence = restore)
                completed && task.occurrence != null -> { // moves on by a day
                    val due = task.due + DAY
                    task.copy(due = due, occurrence = task.occurrence.copy(dueDate = due.toLong()))
                }
                else -> task.copy(completedAt = if (completed) 1000L + completions else 0)
            }
        }

        override fun add(listId: Long, parentId: Long, title: String): Long {
            check()
            val id = 100L + rows.size
            rows[id] = TaskRow(id, parentId, title)
            return id
        }
    }

    private class Setup(val scope: TestScope, val store: FakeStore) {
        var asked = 0
        var timeline: Boolean? = null
        val remote = TasksRemote(store, { asked++ }, { timeline = it }, StandardTestDispatcher(scope.testScheduler))
        val link = FakeLink()

        init {
            connect(link)
        }

        fun connect(link: FakeLink) {
            scope.backgroundScope.launch { remote.run(link) }
            scope.runCurrent()
        }

        fun watch(vararg data: Pair<Int, Any>, link: FakeLink = this.link) {
            link.fromWatch.trySend(mapOf(*data))
            scope.runCurrent()
        }

        fun open(list: Int, view: Int = TasksView.OPEN) = watch(TasksKeys.OPEN_LIST to list, TasksKeys.VIEW to view.toUByte())

        fun change(task: Int, done: Boolean, time: Int, link: FakeLink = this.link, list: Int = 1) =
            set(task, TaskField.DONE, if (done) 1 else 0, time, link, list)

        fun set(task: Int, field: Int, value: Int, time: Int = 1, link: FakeLink = this.link, list: Int = 1) = watch(
            TasksKeys.TASK to task, TasksKeys.LIST to list, TasksKeys.FIELD to field.toUByte(),
            TasksKeys.VALUE to value, TasksKeys.TIME to time, link = link,
        )
    }

    private fun test(vararg tasks: TaskRow, block: suspend Setup.() -> Unit): TestResult = runTest {
        val store = FakeStore()
        tasks.forEach { store.rows[it.id] = it }
        Setup(this, store).block()
    }

    @Test
    fun itsReadyMessageMakesTheWatchAskAndItGetsTheLists() = test {
        assertEquals(mapOf<Int, Any>(TasksKeys.READY to 1), link.sent.single())
        watch(TasksKeys.RELOAD to 1.toUByte())
        assertEquals(listOf("Today", "High priority", "Home", "Work"), link.rows(TasksView.LISTS)?.map { it.title })
    }

    @Test
    fun tasksComeInOrderEachBeforeItsSubtasks() = test(
        TaskRow(1, 0, "undated"), TaskRow(2, 1, "sub", completedAt = 5), TaskRow(3, 0, "due", due = 50),
        TaskRow(4, 0, "urgent", priority = HIGH_PRIORITY), TaskRow(5, 0, "done", completedAt = 9),
    ) {
        open(1)
        assertEquals(
            listOf(
                WatchItem(3, -1, false, "due", due = 50), WatchItem(4, -1, false, "urgent", priority = HIGH_PRIORITY),
                WatchItem(1, -1, false, "undated"), WatchItem(2, 2, true, "sub"),
            ),
            link.rows(TasksView.OPEN),
        )
    }

    @Test
    fun aCompletedTaskStaysInPlaceUntilTheListIsOpenedAgain() = test(TaskRow(1, 0, "a"), TaskRow(2, 0, "b")) {
        open(1)
        change(1, done = true, time = 7)
        assertTrue(link.sent.any { it[TasksKeys.TASK] == 1 && it[TasksKeys.VALUE] == 1 && TasksKeys.ERROR !in it })
        assertEquals(listOf(true, false), link.rows(TasksView.OPEN)?.map { it.done })
        open(1)
        assertEquals(listOf("b"), link.rows(TasksView.OPEN)?.map { it.title })
    }

    @Test
    fun aRepeatingTaskMovesOnOnceAndUndoingPutsItBack() = test(
        TaskRow(1, 0, "bins", due = 10, occurrence = TaskOccurrence(10, 1, 0, 0, "FREQ=DAILY")),
    ) {
        open(1)
        change(1, done = true, time = 7)
        assertEquals(10 + DAY, store.rows.getValue(1).due)
        assertEquals(listOf(true), link.rows(TasksView.OPEN)?.map { it.done }, "it looks completed until the list is left")

        // The answer got lost with the connection: the watch sends the same change in the next session
        val second = FakeLink()
        connect(second)
        change(1, done = true, time = 7, link = second)
        assertEquals(1, store.completions)
        assertTrue(second.sent.any { it[TasksKeys.TASK] == 1 && TasksKeys.ERROR !in it })

        change(1, done = false, time = 8, link = second)
        assertEquals(10, store.rows.getValue(1).due)
    }

    @Test
    fun aNewTaskSentTwiceIsAddedOnce() = test {
        repeat(2) {
            watch(TasksKeys.ADD_TASK to "Milk", TasksKeys.LIST to 1, TasksKeys.REQUEST to -5, TasksKeys.TIME to 9)
        }
        assertEquals(listOf("Milk"), store.rows.values.map { it.title })
        assertEquals(2, link.sent.count { it[TasksKeys.REQUEST] == -5 && it[TasksKeys.TASK] == 100 })
    }

    @Test
    fun withoutPermissionItSaysSoAndAsks() = test {
        store.failure = TasksError.NO_PERMISSION
        watch(TasksKeys.RELOAD to 1.toUByte())
        assertEquals(TasksError.NO_PERMISSION.code, link.sent.last()[TasksKeys.ERROR])
        assertEquals(1, asked)
        store.failure = null
        remote.permissionChanged()
        scope.runCurrent()
        assertEquals(4, link.rows(TasksView.LISTS)?.size)
    }

    @Test
    fun aRefusedChangeIsReported() = test(TaskRow(1, 0, "a")) {
        open(1)
        store.failure = TasksError.READ_ONLY
        change(1, done = true, time = 7)
        assertTrue(link.sent.any { it[TasksKeys.TASK] == 1 && it[TasksKeys.ERROR] == TasksError.READ_ONLY.code })
        store.failure = null
        change(2, done = true, time = 8)
        assertTrue(link.sent.any { it[TasksKeys.TASK] == 2 && it[TasksKeys.ERROR] == TasksError.GONE.code })
    }

    @Test
    fun changesElsewhereArePushedOnlyIfTheyShow() = test(TaskRow(1, 0, "a")) {
        open(1)
        val before = link.sent.size
        store.changes.tryEmit(Unit)
        scope.advanceTimeBy(1000)
        assertEquals(before, link.sent.size)
        store.rows[2] = TaskRow(2, 0, "b")
        store.changes.tryEmit(Unit)
        scope.advanceTimeBy(1000)
        assertEquals(listOf("a", "b"), link.rows(TasksView.OPEN)?.map { it.title })
    }

    @Test
    fun dueDatesPrioritiesAndDeletingReachTheTasks() = test(TaskRow(1, 0, "a"), TaskRow(2, 1, "sub"), TaskRow(3, 0, "b")) {
        open(1)
        set(1, TaskField.DUE, 5000)
        set(1, TaskField.PRIORITY, HIGH_PRIORITY)
        assertEquals(WatchItem(1, -1, false, "a", due = 5000, priority = HIGH_PRIORITY), link.rows(TasksView.OPEN)?.first())
        assertTrue(link.sent.any { it[TasksKeys.FIELD] == TaskField.DUE && it[TasksKeys.VALUE] == 5000 && TasksKeys.ERROR !in it })
        repeat(2) { set(1, TaskField.DELETED, 1) } // the answer to the first one got lost
        assertEquals(listOf("b"), link.rows(TasksView.OPEN)?.map { it.title })
        assertFalse(link.sent.any { TasksKeys.ERROR in it })
    }

    @Test
    fun theListsAcrossAllOthersShowASubtaskByItselfAndKeepItWhenCompleted() = test(
        TaskRow(1, 0, "trip"), TaskRow(2, 1, "book the train", due = 50),
    ) {
        open(SmartList.TODAY.toInt())
        assertEquals(listOf(WatchItem(2, -1, false, "book the train", due = 50)), link.rows(TasksView.OPEN))
        change(2, done = true, time = 7, list = SmartList.TODAY.toInt())
        assertEquals(listOf(WatchItem(2, -1, true, "book the train", due = 50)), link.rows(TasksView.OPEN))
    }

    @Test
    fun theFullTextHasTheNotes() = test(TaskRow(1, 0, "a", notes = "call first\n")) {
        open(1)
        assertEquals(true, link.rows(TasksView.OPEN)?.single()?.hasNotes)
        watch(TasksKeys.GET_TEXT to 1, TasksKeys.LIST to 1)
        assertEquals("a\n\ncall first", link.sent.last()[TasksKeys.TEXT])
    }

    @Test
    fun dueCodesGoThereAndBack() {
        val zone = ZoneId.of("Europe/Berlin")
        val day = LocalDate.of(2027, 7, 3)
        val evening = dueCode(day.toEpochDay(), 18 * 60 + 15)
        assertEquals(day.atTime(18, 15).atZone(zone).toInstant().toEpochMilli(), dueMillis(evening, zone))
        assertEquals(evening, dueCode(dueMillis(evening, zone), allDay = false, zone))
        val whole = dueCode(day.toEpochDay(), null)
        assertTrue(isAllDay(whole) && whole < dueCode(day.toEpochDay(), 0))
        assertEquals(whole, dueCode(day.atTime(12, 0).atZone(zone).toInstant().toEpochMilli(), allDay = true, zone))
        assertEquals(NO_DUE, dueCode(0, false, zone))
        assertEquals(Instant.parse("2027-07-03T00:00:00Z"), pinTime(whole, zone))
        assertEquals(Instant.parse("2027-07-03T16:15:00Z"), pinTime(evening, zone))
    }

    @Test
    fun completingFromTheTimelineWorksOnceForEachOccurrence() = test(
        TaskRow(1, 0, "bins", due = 1441 * 20000, occurrence = TaskOccurrence(1441L * 20000, 1, 0, 0, "FREQ=DAILY")),
    ) {
        val pin = pinOf(store.rows.getValue(1), "Home", ZoneId.systemDefault())
        val (complete, open) = pin.content.actions
        assertEquals(TimelineItem.Action.Type.OpenWatchapp, open.type)
        assertNull(remote.onPinAction(pin, open))
        assertEquals(true, remote.onPinAction(pin, complete)?.success)
        assertEquals(false, remote.onPinAction(pin, complete)?.success, "the pin is of the occurrence before")
        assertEquals(1, store.completions)
    }

    @Test
    fun theTimelineFollowsTheTasksWhileItIsWanted() = test(TaskRow(1, 0, "a"), TaskRow(2, 0, "b", due = 1441 * 20000)) {
        val shown = mutableListOf<List<String?>>()
        val wanted = MutableStateFlow(false)
        val fake = object : Timeline {
            override fun insertOrReplace(pin: TimelinePin) = error("not used")
            override fun delete(pinUuid: Uuid) = error("not used")
            override suspend fun syncPins(parentId: Uuid, pins: List<TimelinePin>) {
                shown += pins.map { it.backingId }
            }
        }
        TasksTimeline(store, fake, wanted, StandardTestDispatcher(scope.testScheduler)) { LocalDate.ofEpochDay(20001) }
            .start(scope.backgroundScope)
        scope.advanceTimeBy(5000)
        assertEquals(listOf<List<String?>>(emptyList()), shown)
        wanted.value = true
        scope.advanceTimeBy(5000)
        assertEquals(listOf<String?>("2"), shown.last())
        store.rows[1] = store.rows.getValue(1).copy(due = 1441 * 20001)
        store.changes.tryEmit(Unit)
        scope.advanceTimeBy(5000)
        assertEquals(listOf<String?>("2", "1"), shown.last())
        wanted.value = false
        scope.advanceTimeBy(5000)
        assertEquals(emptyList(), shown.last())
    }

    @Test
    fun itPassesOnWhetherTheTimelineIsWanted() = test {
        watch(TasksKeys.TIMELINE to 1.toUByte())
        assertEquals(true, timeline)
    }

    @Test
    fun namesAreShortenedBetweenCharactersAndMessagesFitTheInbox() {
        assertEquals("abc", shorten(" abc ", 100))
        val short = shorten("ü".repeat(80), MAX_NAME)
        assertEquals("ü".repeat(48) + "…", short)
        assertEquals("🙂…", shorten("🙂🙂🙂", 10))
        assertContentEquals(
            byteArrayOf(1, 1, 0, 0, 2, 1, 0, 0, -1, -1, 0x37, 1, 'x'.code.toByte()),
            pack(WatchItem(257, -1, true, "x", due = 258, priority = HIGH_PRIORITY, repeats = true, hasNotes = true)),
        )

        val messages = itemMessages(TasksView.OPEN, 1, List(200) { WatchItem(it + 1, -1, false, "Task number $it") }, more = true)
        val chunks = messages.filter { TasksKeys.DATA in it }
        assertTrue(chunks.all { (it[TasksKeys.DATA] as ByteArray).size <= MAX_DATA })
        assertEquals(0, chunks.first()[TasksKeys.INDEX])
        assertEquals(mapOf<Int, Any>(TasksKeys.DONE to 1, TasksKeys.MORE to 1), messages.last())
    }

    private companion object {
        const val DAY = 1441
    }
}
