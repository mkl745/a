package com.example.planner.core.service

import com.example.planner.core.R
import com.example.planner.core.model.Priority
import com.example.planner.core.model.Project
import com.example.planner.core.model.Recurrence
import com.example.planner.core.model.Task
import com.example.planner.core.model.ValidationException
import com.example.planner.core.model.ValidationException.Field
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Business rules shared by the editor, the importer and the sample-data seeder. */
object Validator {
    private val TAG = Regex("[a-z0-9-]{1,24}")
    const val MAX_TITLE = 120

    /** Normalizes user input ("Work, #Home  urgent-ish" -> [work, home, urgent-ish]). */
    fun parseTags(text: String): List<String> =
        text.split(',', ' ', ';').map { it.trim().removePrefix("#").lowercase() }.filter { it.isNotEmpty() }.distinct()

    fun check(task: Task, projectExists: (Long) -> Boolean) {
        val title = task.title.trim()
        if (title.isEmpty()) throw ValidationException(Field.TITLE, R.string.error_title_empty)
        if (title.length > MAX_TITLE) throw ValidationException(Field.TITLE, R.string.error_title_long)
        if (task.tags.any { !TAG.matches(it) }) throw ValidationException(Field.TAGS, R.string.error_tag_invalid)
        if (task.dueDay != null && task.dueDay < MIN_DAY) throw ValidationException(Field.DUE, R.string.error_due_invalid)
        if (task.recurrence != Recurrence.NONE && task.dueDay == null) {
            throw ValidationException(Field.RECURRENCE, R.string.error_recurrence_needs_due)
        }
        if (task.projectId != null && !projectExists(task.projectId)) {
            throw ValidationException(Field.PROJECT, R.string.error_project_missing)
        }
    }

    fun checkProject(project: Project, nameTaken: (String, Long) -> Boolean) {
        if (project.name.isBlank()) throw ValidationException(Field.PROJECT_NAME, R.string.error_project_name_empty)
        if (nameTaken(project.name.trim(), project.id)) throw ValidationException(Field.PROJECT_NAME, R.string.error_project_name_taken)
    }

    /** 2000-01-01 */
    private const val MIN_DAY = 10957L
}

/** JSON export / import. Projects are referenced by name, so backups merge cleanly into another install. */
object JsonBackup {
    const val FORMAT = "mnbe-planner"
    const val VERSION = 1

    fun export(projects: List<Project>, tasks: List<Task>, now: Long = System.currentTimeMillis()): String {
        val names = projects.associate { it.id to it.name }
        val root = JSONObject()
            .put("format", FORMAT)
            .put("version", VERSION)
            .put("exportedAt", now)
        root.put("projects", JSONArray().apply {
            projects.forEach { p ->
                put(JSONObject().put("name", p.name).put("color", p.color).put("archived", p.archived).put("createdAt", p.createdAt))
            }
        })
        root.put("tasks", JSONArray().apply {
            tasks.forEach { t ->
                val o = JSONObject()
                    .put("title", t.title)
                    .put("notes", t.notes)
                    .put("priority", t.priority.key)
                    .put("recurrence", t.recurrence.key)
                    .put("done", t.done)
                    .put("createdAt", t.createdAt)
                    .put("tags", JSONArray(t.tags))
                t.dueDay?.let { o.put("dueDay", it) }
                t.completedDay?.let { o.put("completedDay", it) }
                t.projectId?.let { names[it] }?.let { o.put("project", it) }
                put(o)
            }
        })
        return root.toString(2)
    }

    class Parsed(val projects: List<Project>, val tasks: List<Pair<Task, String?>>)

    /** Parses a backup; tasks come with the name of their project (resolved by the repository). */
    fun parse(text: String): Parsed {
        val root = try { JSONObject(text.trim()) } catch (e: JSONException) {
            throw ValidationException(Field.BACKUP, R.string.error_backup_format)
        }
        if (root.optString("format") != FORMAT) throw ValidationException(Field.BACKUP, R.string.error_backup_format)
        if (root.optInt("version", 0) > VERSION) throw ValidationException(Field.BACKUP, R.string.error_backup_version)
        val projects = ArrayList<Project>()
        val pa = root.optJSONArray("projects") ?: JSONArray()
        for (i in 0 until pa.length()) {
            val o = pa.getJSONObject(i)
            projects += Project(name = o.getString("name"), color = o.optInt("color", 0xFF607D8B.toInt()),
                archived = o.optBoolean("archived"), createdAt = o.optLong("createdAt", System.currentTimeMillis()))
        }
        val tasks = ArrayList<Pair<Task, String?>>()
        val ta = root.optJSONArray("tasks") ?: JSONArray()
        for (i in 0 until ta.length()) {
            val o = ta.getJSONObject(i)
            val tags = o.optJSONArray("tags")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()
            val task = Task(
                title = o.getString("title"),
                notes = o.optString("notes"),
                priority = Priority.fromKey(o.optInt("priority", 1)),
                recurrence = Recurrence.fromKey(o.optInt("recurrence", 0)),
                done = o.optBoolean("done"),
                dueDay = if (o.has("dueDay")) o.getLong("dueDay") else null,
                completedDay = if (o.has("completedDay")) o.getLong("completedDay") else null,
                createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                tags = tags,
            )
            tasks += task to (if (o.has("project")) o.getString("project") else null)
        }
        return Parsed(projects, tasks)
    }
}
