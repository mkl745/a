package com.example.planner.core.repo

import android.content.Context
import android.content.res.Resources
import android.os.Handler
import android.os.Looper
import com.example.planner.core.R
import com.example.planner.core.db.PlannerDatabase
import com.example.planner.core.db.ProjectDao
import com.example.planner.core.db.TaskDao
import com.example.planner.core.model.Priority
import com.example.planner.core.model.Project
import com.example.planner.core.model.ProjectSummary
import com.example.planner.core.model.Recurrence
import com.example.planner.core.model.Sort
import com.example.planner.core.model.Stats
import com.example.planner.core.model.Task
import com.example.planner.core.model.TaskFilter
import com.example.planner.core.service.JsonBackup
import com.example.planner.core.service.Query
import com.example.planner.core.service.RecurrenceRules
import com.example.planner.core.service.StatsCalculator
import com.example.planner.core.service.Validator
import com.example.planner.core.util.Dates
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * The app's single source of truth. Every operation runs on one background thread (so writes
 * are serialized without locks) and reports back on the main thread; listeners are told after
 * every change so open screens refresh themselves.
 */
class PlannerRepository private constructor(context: Context) {
    fun interface Listener { fun onChanged() }
    fun interface Callback<T> { fun onResult(value: T) }

    private val app = context.applicationContext
    val resources: Resources get() = app.resources
    private val helper = PlannerDatabase(app)
    private val tasks = TaskDao(helper)
    private val projects = ProjectDao(helper)
    private val io: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "planner-io").apply { isDaemon = true } }
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArrayList<Listener>()

    fun addListener(l: Listener) { listeners += l }
    fun removeListener(l: Listener) { listeners -= l }

    // ------------------------------------------------------------------ reads
    fun tasks(filter: TaskFilter, sort: Sort, cb: Callback<List<Task>>) = run({ tasks.list(filter, sort, Dates.today()) }, cb)

    fun task(id: Long, cb: Callback<Task?>) = run({ tasks.get(id) }, cb)

    fun search(text: String, cb: Callback<Pair<Query, List<Task>>>) = run({
        val q = Query.parse(text)
        q to (if (q.isEmpty) emptyList() else tasks.search(q, Dates.today()))
    }, cb)

    fun projects(cb: Callback<List<ProjectSummary>>) = run({ projects.summaries(Dates.today()) }, cb)

    fun projectList(cb: Callback<List<Project>>) = run({ projects.all().filter { !it.archived } }, cb)

    fun project(id: Long, cb: Callback<Project?>) = run({ projects.get(id) }, cb)

    fun stats(cb: Callback<Stats>) = run({ StatsCalculator.compute(tasks.all(), Dates.today()) }, cb)

    // ------------------------------------------------------------------ writes
    /** Validates and saves; returns the task id. Errors (e.g. ValidationException) go to [onError]. */
    fun saveTask(task: Task, cb: Callback<Long>, onError: Callback<Throwable>) = run({
        val clean = task.copy(title = task.title.trim(), notes = task.notes.trim())
        Validator.check(clean) { id -> projects.get(id) != null }
        if (clean.id == 0L) tasks.insert(clean) else { tasks.update(clean); clean.id }
    }, cb, onError, notify = true)

    /**
     * Marks a task done or open. Completing a repeating task also schedules the next
     * occurrence; the result is that new task (or null).
     */
    fun setDone(id: Long, done: Boolean, cb: Callback<Task?>? = null) = run({
        val t = tasks.get(id) ?: return@run null
        val today = Dates.today()
        tasks.update(t.copy(done = done, completedDay = if (done) today else null))
        if (done && t.recurrence != Recurrence.NONE && t.dueDay != null) {
            val next = t.copy(id = 0, done = false, completedDay = null, createdAt = System.currentTimeMillis(),
                dueDay = RecurrenceRules.nextAfter(t.dueDay, t.recurrence, today))
            next.copy(id = tasks.insert(next))
        } else null
    }, cb, notify = true)

    fun deleteTask(id: Long, cb: Callback<Task?>? = null) = run({
        val t = tasks.get(id)
        tasks.delete(id)
        t
    }, cb, notify = true)

    /** Re-inserts a task removed with [deleteTask] (undo). */
    fun restoreTask(task: Task, cb: Callback<Long>? = null) = run({
        tasks.insert(task.copy(id = 0, projectId = task.projectId?.takeIf { projects.get(it) != null }))
    }, cb, notify = true)

    fun clearCompleted(cb: Callback<Int>) = run({ tasks.deleteCompleted() }, cb, notify = true)

    fun saveProject(project: Project, cb: Callback<Long>, onError: Callback<Throwable>) = run({
        val clean = project.copy(name = project.name.trim())
        Validator.checkProject(clean) { name, selfId -> projects.findByName(name)?.let { it.id != selfId } ?: false }
        if (clean.id == 0L) projects.insert(clean) else { projects.update(clean); clean.id }
    }, cb, onError, notify = true)

    fun deleteProject(id: Long, cb: Callback<Int>? = null) = run({ projects.delete(id) }, cb, notify = true)

    // ------------------------------------------------------------------ backup
    fun exportJson(cb: Callback<String>) = run({ JsonBackup.export(projects.all(), tasks.all()) }, cb)

    /** Merges a backup into the database (or replaces it). Returns the number of imported tasks. */
    fun importJson(text: String, replace: Boolean, cb: Callback<Int>, onError: Callback<Throwable>) = run({
        val parsed = JsonBackup.parse(text)
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            if (replace) { tasks.deleteAll(); projects.deleteAll() }
            for (p in parsed.projects) if (projects.findByName(p.name) == null) projects.insert(p)
            val ids = projects.all().associate { it.name.lowercase() to it.id }
            var n = 0
            for ((task, projectName) in parsed.tasks) {
                val t = task.copy(projectId = projectName?.let { ids[it.lowercase()] }, tags = task.tags.map { it.lowercase() })
                Validator.check(t) { true }
                tasks.insert(t)
                n++
            }
            db.setTransactionSuccessful()
            n
        } finally {
            db.endTransaction()
        }
    }, cb, onError, notify = true)

    /** A realistic data set so a fresh install has something to show. */
    fun seedSampleData(cb: Callback<Int>? = null) = run({
        val today = Dates.today()
        val r = app.resources
        fun color(id: Int) = r.getColor(id, null)
        val work = ensureProject("Work", color(R.color.project_indigo))
        val home = ensureProject("Home", color(R.color.project_teal))
        val trip = ensureProject("Lisbon trip", color(R.color.project_amber))
        val samples = listOf(
            Task(title = "Finish quarterly report", notes = "Numbers from finance are in the shared folder", projectId = work,
                priority = Priority.URGENT, dueDay = today, tags = listOf("report", "q4")),
            Task(title = "Review pull requests", projectId = work, priority = Priority.HIGH, dueDay = today + 1, tags = listOf("code")),
            Task(title = "Team stand-up notes", projectId = work, dueDay = today, recurrence = Recurrence.WEEKDAYS, tags = listOf("meeting")),
            Task(title = "Prepare onboarding slides", projectId = work, priority = Priority.LOW, dueDay = today + 9),
            Task(title = "Pay electricity bill", projectId = home, priority = Priority.HIGH, dueDay = today - 2,
                recurrence = Recurrence.MONTHLY, tags = listOf("bills")),
            Task(title = "Water the plants", projectId = home, dueDay = today, recurrence = Recurrence.DAILY),
            Task(title = "Fix the squeaky door", projectId = home, priority = Priority.LOW, tags = listOf("diy")),
            Task(title = "Book flights", projectId = trip, priority = Priority.HIGH, dueDay = today + 3, tags = listOf("travel")),
            Task(title = "Find a place to stay in Alfama", projectId = trip, dueDay = today + 5, tags = listOf("travel")),
            Task(title = "Learn ten Portuguese phrases", projectId = trip, priority = Priority.LOW, tags = listOf("fun")),
            Task(title = "Call the dentist", priority = Priority.NORMAL, dueDay = today - 1),
            Task(title = "Read \"The Pragmatic Programmer\"", notes = "Chapter 3 next", tags = listOf("books")),
        )
        samples.forEach { tasks.insert(it) }
        // Some history, so the dashboard chart and streak are not empty.
        val history = listOf(0, 0, 1, 1, 1, 2, 3, 4, 6)
        history.forEachIndexed { i, ago ->
            tasks.insert(Task(title = "Done earlier #${i + 1}", projectId = if (i % 2 == 0) work else home, done = true,
                completedDay = today - ago, dueDay = today - ago, createdAt = System.currentTimeMillis() - ago * 86_400_000L))
        }
        samples.size + history.size
    }, cb, notify = true)

    // ------------------------------------------------------------------ internals
    private fun ensureProject(name: String, color: Int): Long =
        projects.findByName(name)?.id ?: projects.insert(Project(name = name, color = color))

    private fun <T> run(work: () -> T, cb: Callback<T>?, onError: Callback<Throwable>? = null, notify: Boolean = false) {
        io.execute {
            try {
                val value = work()
                main.post {
                    cb?.onResult(value)
                    if (notify) listeners.forEach { it.onChanged() }
                }
            } catch (t: Throwable) {
                main.post {
                    if (onError != null) onError.onResult(t) else throw RuntimeException("Planner background task failed", t)
                }
            }
        }
    }

    companion object {
        @Volatile private var instance: PlannerRepository? = null

        fun get(context: Context): PlannerRepository =
            instance ?: synchronized(this) { instance ?: PlannerRepository(context).also { instance = it } }
    }
}
