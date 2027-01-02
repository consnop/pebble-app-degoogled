package com.anopticlabs.gravel.tasks

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.database.ContentObserver
import android.database.Cursor
import android.net.Uri
import android.os.Handler
import android.os.Looper
import co.touchlab.kermit.Logger
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow

/**
 * The tasks in Tasks.org, through its content provider API (Tasks.org 15.12 and later):
 * https://github.com/tasks/tasks/blob/main/CONTENT_PROVIDER.md. Syncing them is up to Tasks.org and
 * the sync apps it works with, such as DAVx5. The API is a v0: columns may change.
 */
class TasksOrgStore(private val resolver: ContentResolver) : TaskStore {
    override val changes: Flow<Unit> = callbackFlow {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                trySend(Unit)
            }
        }
        resolver.registerContentObserver(BASE, true, observer) // throws without the app or the permission
        awaitClose { resolver.unregisterContentObserver(observer) }
    }

    override fun lists(): List<TaskList> = query(LISTS, arrayOf("_id", "title", "order"), "limit" to "$MAX_ROWS") { c ->
        c.getInt(2) to TaskList(c.getLong(0), c.getString(1))
    }.sortedWith(compareBy({ it.first }, { it.second.title.lowercase() })).map { it.second }

    override fun openTasks(listId: Long): List<TaskRow> =
        withSubtasks(tasks(*membersOf(listId), "completed" to "0")).map { it.row }

    private fun membersOf(listId: Long): Array<Pair<String, String>> = when (listId) {
        SmartList.TODAY -> arrayOf("due_after" to "0", "due_before" to "${LocalDate.now().plusDays(1)}")
        SmartList.HIGH_PRIORITY -> arrayOf("priority" to PRIORITIES[HIGH_PRIORITY])
        else -> arrayOf("list_id" to "$listId")
    }

    override fun completedTasks(listId: Long): List<TaskRow> {
        // The API doesn't sort by when a task was completed; the last change comes close
        val recent = tasks(*membersOf(listId), "completed" to "1", "sort" to "modified", "sort_desc" to "1", limit = RECENT)
        val roots = recent.filter { it.row.parentId == 0L || SmartList.isSmart(listId) }.sortedByDescending { it.row.completedAt }.take(MAX_COMPLETED)
        return withSubtasks(roots).map { it.row }
    }

    override fun families(ids: Collection<Long>): List<TaskRow> {
        val roots = byIds("_id", ids).map { task ->
            generateSequence(task) { child -> child.row.parentId.takeIf { it != 0L }?.let { byIds("_id", listOf(it)).firstOrNull() } }
                .take(MAX_DEPTH).last()
        }
        return withSubtasks(roots.distinctBy { it.row.id }).map { it.row }
    }

    override fun withSubtasks(ids: Collection<Long>): List<TaskRow> = withSubtasks(byIds("_id", ids)).map { it.row }

    override fun dueFrom(day: Long, limit: Int): List<TaskRow> =
        // "due_after" is exclusive, and a task may be due at midnight
        tasks("due_after" to "${LocalDate.ofEpochDay(day - 1)}T23:59:59", "completed" to "0", "sort" to "due", limit = limit).map { it.row }

    override fun task(id: Long): TaskRow? = byIds("_id", listOf(id)).firstOrNull()?.row

    override fun setCompleted(id: Long, completed: Boolean, restore: TaskOccurrence?) {
        update(id, ContentValues().apply { put("completed_at", if (completed) System.currentTimeMillis() else 0L) })
        if (restore == null) return
        update(
            id,
            ContentValues().apply {
                put("due_date", restore.dueDate)
                put("due_all_day", restore.dueAllDay)
                put("start_date", restore.startDate)
                put("start_all_day", restore.startAllDay)
                put("recurrence", restore.recurrence)
            },
        )
    }

    override fun add(listId: Long, parentId: Long, title: String): Long = calling {
        val values = ContentValues().apply {
            put("title", title)
            if (parentId != 0L) {
                put("parent_id", parentId)
                put("list_id", task(parentId)?.listId ?: throw TasksException(TasksError.GONE))
            } else if (listId == SmartList.TODAY) { // without a list, it goes to the user's default one
                put("due_date", "${LocalDate.now()}")
                put("due_all_day", 1)
            } else if (listId == SmartList.HIGH_PRIORITY) {
                put("priority", PRIORITIES[HIGH_PRIORITY])
            } else {
                put("list_id", listId)
            }
        }
        val uri = resolver.insert(TASKS, values) ?: throw TasksException(TasksError.NO_TASKS_APP)
        ContentUris.parseId(uri)
    }

    override fun setPriority(id: Long, priority: Int) =
        update(id, ContentValues().apply { put("priority", PRIORITIES[priority]) })

    override fun setDue(id: Long, due: Int) {
        val timed = due != NO_DUE && !isAllDay(due)
        update(
            id,
            ContentValues().apply {
                put("due_date", dueMillis(due, ZoneId.systemDefault()))
                put("due_all_day", if (due == NO_DUE || timed) 0 else 1)
            },
        )
        // The API sets no reminders by itself, and a time is of little use without one
        if (timed) {
            try {
                remindWhenDue(id)
            } catch (e: Exception) {
                logger.w(e) { "the task is due, but has no reminder" }
            }
        }
    }

    /** Unless the task has a reminder already. */
    private fun remindWhenDue(id: Long) {
        if (query(REMINDERS, arrayOf("_id"), "task_id" to "$id", "limit" to "1") { it.getLong(0) }.isNotEmpty()) return
        val values = ContentValues().apply {
            put("task_id", id)
            put("type", "relative_due")
            put("offset_ms", 0L)
        }
        calling { resolver.insert(REMINDERS, values) }
    }

    override fun delete(id: Long) {
        calling { resolver.delete(ContentUris.withAppendedId(TASKS, id), null, null) }
    }

    private fun update(id: Long, values: ContentValues) = calling {
        if (resolver.update(ContentUris.withAppendedId(TASKS, id), values, null, null) == 0) {
            throw TasksException(TasksError.GONE)
        }
    }

    private class Task(val row: TaskRow, val hasSubtasks: Boolean)

    private fun byIds(parameter: String, ids: Collection<Long>): List<Task> =
        ids.chunked(IDS_PER_QUERY).flatMap { chunk -> tasks(*chunk.map { parameter to "$it" }.toTypedArray()) }

    private fun withSubtasks(tasks: List<Task>): List<Task> {
        val found = tasks.associateByTo(LinkedHashMap()) { it.row.id }
        var level = tasks
        repeat(MAX_DEPTH) {
            level = byIds("parent_id", level.filter { it.hasSubtasks }.map { it.row.id })
            level.forEach { found.putIfAbsent(it.row.id, it) }
        }
        return found.values.toList()
    }

    private fun tasks(vararg parameters: Pair<String, String>, limit: Int = MAX_ROWS): List<Task> {
        val zone = ZoneId.systemDefault()
        return query(TASKS, TASK_COLUMNS, *parameters, "limit" to "$limit") { c ->
            val recurrence = c.getString(5)
            Task(
                TaskRow(
                    id = c.getLong(0),
                    parentId = c.getLong(1),
                    title = c.getString(2),
                    completedAt = c.getLong(3),
                    due = dueCode(c.getLong(6), c.getInt(7) != 0, zone),
                    priority = PRIORITIES.indexOf(c.getString(4)).coerceAtLeast(0),
                    notes = c.getString(11),
                    listId = c.getLong(12),
                    occurrence = if (recurrence.isNullOrEmpty()) {
                        null
                    } else {
                        TaskOccurrence(c.getLong(6), c.getInt(7), c.getLong(8), c.getInt(9), recurrence)
                    },
                ),
                hasSubtasks = c.getInt(10) > 0,
            )
        }
    }

    private fun <T> query(
        collection: Uri,
        columns: Array<String>,
        vararg parameters: Pair<String, String>,
        read: (Cursor) -> T,
    ): List<T> = calling {
        val uri = collection.buildUpon().apply { parameters.forEach { (name, value) -> appendQueryParameter(name, value) } }.build()
        // Null means that there is no such provider
        val cursor = resolver.query(uri, columns, null, null, null) ?: throw TasksException(TasksError.NO_TASKS_APP)
        cursor.use { c -> buildList { while (c.moveToNext()) add(read(c)) } }
    }

    private fun <T> calling(block: () -> T): T = try {
        block()
    } catch (e: SecurityException) {
        throw TasksException(TasksError.NO_PERMISSION, e)
    } catch (e: UnsupportedOperationException) {
        throw TasksException(TasksError.READ_ONLY, e)
    }

    private companion object {
        val logger = Logger.withTag("TasksOrgStore")
        val BASE: Uri = Uri.parse("content://org.tasks.api/v0")
        val TASKS: Uri = Uri.parse("content://org.tasks.api/v0/tasks")
        val REMINDERS: Uri = Uri.parse("content://org.tasks.api/v0/reminders")
        val LISTS: Uri = Uri.parse("content://org.tasks.api/v0/lists")
        val TASK_COLUMNS = arrayOf(
            "_id", "parent_id", "title", "completed_at", "priority", "recurrence",
            "due_date", "due_all_day", "start_date", "start_all_day", "child_count", "notes", "list_id",
        )
        val PRIORITIES = listOf("none", "low", "medium", "high")
        const val MAX_ROWS = 1000
        const val RECENT = 200
        const val MAX_COMPLETED = 50
        const val IDS_PER_QUERY = 100
        const val MAX_DEPTH = 8
    }
}
