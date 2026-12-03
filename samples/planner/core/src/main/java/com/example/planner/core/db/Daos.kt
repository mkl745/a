package com.example.planner.core.db

import android.content.ContentValues
import android.database.Cursor
import com.example.planner.core.model.Priority
import com.example.planner.core.model.Project
import com.example.planner.core.model.ProjectSummary
import com.example.planner.core.model.Recurrence
import com.example.planner.core.model.Sort
import com.example.planner.core.model.Task
import com.example.planner.core.model.TaskFilter
import com.example.planner.core.service.Query

/** Data access for tasks. All methods are blocking; the repository calls them off the main thread. */
class TaskDao(private val helper: PlannerDatabase) {

    fun list(filter: TaskFilter, sort: Sort, today: Long): List<Task> {
        val (where, args) = when (filter) {
            TaskFilter.All -> "1" to emptyArray<String>()
            TaskFilter.Today -> "t.done = 0 AND t.due_day <= ?" to arrayOf(today.toString())
            TaskFilter.Upcoming -> "t.done = 0 AND t.due_day > ?" to arrayOf(today.toString())
            TaskFilter.Overdue -> "t.done = 0 AND t.due_day < ?" to arrayOf(today.toString())
            TaskFilter.Completed -> "t.done = 1" to emptyArray()
            TaskFilter.Inbox -> "t.project_id IS NULL" to emptyArray()
            is TaskFilter.ByProject -> "t.project_id = ?" to arrayOf(filter.projectId.toString())
        }
        val order = if (filter == TaskFilter.Completed) "t.completed_day DESC, t.id DESC" else "t.done, " + orderBy(sort)
        return query("WHERE $where ORDER BY $order", args)
    }

    fun search(q: Query, today: Long): List<Task> {
        val clauses = ArrayList<String>()
        val args = ArrayList<String>()
        for (word in q.words) {
            clauses += "(t.title LIKE ? ESCAPE '\\' OR t.notes LIKE ? ESCAPE '\\')"
            val like = "%" + escapeLike(word) + "%"
            args += like; args += like
        }
        for (tag in q.tags) { clauses += "t.tags LIKE ?"; args += "%,$tag,%" }
        q.priority?.let { clauses += "t.priority = ?"; args += it.key.toString() }
        q.project?.let { clauses += "p.name LIKE ? ESCAPE '\\'"; args += escapeLike(it) + "%" }
        when (q.due) {
            Query.Due.TODAY -> { clauses += "t.due_day = ?"; args += today.toString() }
            Query.Due.OVERDUE -> { clauses += "t.done = 0 AND t.due_day < ?"; args += today.toString() }
            Query.Due.WEEK -> { clauses += "t.due_day BETWEEN ? AND ?"; args += today.toString(); args += (today + 6).toString() }
            Query.Due.NONE -> clauses += "t.due_day IS NULL"
            null -> {}
        }
        q.done?.let { clauses += "t.done = ?"; args += if (it) "1" else "0" }
        val where = if (clauses.isEmpty()) "1" else clauses.joinToString(" AND ")
        return query("WHERE $where ORDER BY t.done, " + orderBy(Sort.DUE) + " LIMIT 200", args.toTypedArray())
    }

    fun get(id: Long): Task? = query("WHERE t.id = ?", arrayOf(id.toString())).firstOrNull()

    fun all(): List<Task> = query("ORDER BY t.id", emptyArray())

    fun insert(task: Task): Long = helper.writableDatabase.insertOrThrow("tasks", null, values(task))

    fun update(task: Task): Int = helper.writableDatabase.update("tasks", values(task), "id = ?", arrayOf(task.id.toString()))

    fun delete(id: Long): Int = helper.writableDatabase.delete("tasks", "id = ?", arrayOf(id.toString()))

    fun deleteCompleted(): Int = helper.writableDatabase.delete("tasks", "done = 1", null)

    fun deleteAll(): Int = helper.writableDatabase.delete("tasks", null, null)

    private fun orderBy(sort: Sort) = when (sort) {
        Sort.DUE -> "t.due_day IS NULL, t.due_day, t.priority DESC, t.id"
        Sort.PRIORITY -> "t.priority DESC, t.due_day IS NULL, t.due_day, t.id"
        Sort.CREATED -> "t.created_at DESC, t.id DESC"
        Sort.TITLE -> "t.title COLLATE NOCASE, t.id"
    }

    private fun query(tail: String, args: Array<String>): List<Task> {
        val sql = "SELECT t.id, t.title, t.notes, t.project_id, t.priority, t.due_day, t.recurrence, t.done, " +
            "t.completed_day, t.created_at, t.tags, p.name, p.color FROM tasks t LEFT JOIN projects p ON p.id = t.project_id $tail"
        helper.readableDatabase.rawQuery(sql, args).use { c ->
            val out = ArrayList<Task>(c.count)
            while (c.moveToNext()) out += read(c)
            return out
        }
    }

    private fun read(c: Cursor) = Task(
        id = c.getLong(0),
        title = c.getString(1),
        notes = c.getString(2),
        projectId = c.longOrNull(3),
        priority = Priority.fromKey(c.getInt(4)),
        dueDay = c.longOrNull(5),
        recurrence = Recurrence.fromKey(c.getInt(6)),
        done = c.getInt(7) != 0,
        completedDay = c.longOrNull(8),
        createdAt = c.getLong(9),
        tags = decodeTags(c.getString(10)),
        projectName = if (c.isNull(11)) null else c.getString(11),
        projectColor = if (c.isNull(12)) null else c.getInt(12),
    )

    private fun values(t: Task) = ContentValues().apply {
        put("title", t.title)
        put("notes", t.notes)
        if (t.projectId == null) putNull("project_id") else put("project_id", t.projectId)
        put("priority", t.priority.key)
        if (t.dueDay == null) putNull("due_day") else put("due_day", t.dueDay)
        put("recurrence", t.recurrence.key)
        put("done", if (t.done) 1 else 0)
        if (t.completedDay == null) putNull("completed_day") else put("completed_day", t.completedDay)
        put("created_at", t.createdAt)
        put("tags", encodeTags(t.tags))
    }

    companion object {
        fun encodeTags(tags: List<String>): String = if (tags.isEmpty()) "" else tags.joinToString(",", ",", ",")
        fun decodeTags(s: String): List<String> = s.split(',').filter { it.isNotEmpty() }
        private fun escapeLike(s: String) = s.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
    }
}

class ProjectDao(private val helper: PlannerDatabase) {

    fun summaries(today: Long, includeArchived: Boolean = false): List<ProjectSummary> {
        val sql = """SELECT p.id, p.name, p.color, p.archived, p.created_at,
                COUNT(t.id), COALESCE(SUM(t.done), 0),
                COALESCE(SUM(CASE WHEN t.done = 0 AND t.due_day < ? THEN 1 ELSE 0 END), 0)
            FROM projects p LEFT JOIN tasks t ON t.project_id = p.id
            ${if (includeArchived) "" else "WHERE p.archived = 0"}
            GROUP BY p.id ORDER BY p.name COLLATE NOCASE"""
        helper.readableDatabase.rawQuery(sql, arrayOf(today.toString())).use { c ->
            val out = ArrayList<ProjectSummary>()
            while (c.moveToNext()) out += ProjectSummary(read(c), c.getInt(5), c.getInt(6), c.getInt(7))
            return out
        }
    }

    fun all(): List<Project> = helper.readableDatabase.rawQuery(
        "SELECT id, name, color, archived, created_at FROM projects ORDER BY name COLLATE NOCASE", null
    ).use { c -> ArrayList<Project>().apply { while (c.moveToNext()) add(read(c)) } }

    fun get(id: Long): Project? = all().firstOrNull { it.id == id }

    fun findByName(name: String): Project? = all().firstOrNull { it.name.equals(name, ignoreCase = true) }

    fun insert(p: Project): Long = helper.writableDatabase.insertOrThrow("projects", null, values(p))

    fun update(p: Project): Int = helper.writableDatabase.update("projects", values(p), "id = ?", arrayOf(p.id.toString()))

    /** Tasks of a deleted project move to the inbox (ON DELETE SET NULL). */
    fun delete(id: Long): Int = helper.writableDatabase.delete("projects", "id = ?", arrayOf(id.toString()))

    fun deleteAll(): Int = helper.writableDatabase.delete("projects", null, null)

    private fun read(c: Cursor) = Project(c.getLong(0), c.getString(1), c.getInt(2), c.getInt(3) != 0, c.getLong(4))

    private fun values(p: Project) = ContentValues().apply {
        put("name", p.name)
        put("color", p.color)
        put("archived", if (p.archived) 1 else 0)
        put("created_at", p.createdAt)
    }
}

private fun Cursor.longOrNull(i: Int): Long? = if (isNull(i)) null else getLong(i)
