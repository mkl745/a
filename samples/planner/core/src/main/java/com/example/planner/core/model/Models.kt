package com.example.planner.core.model

import com.example.planner.core.R

/** Task priority. [key] is what gets persisted, so renaming or obfuscating the enum is safe. */
enum class Priority(val key: Int, val labelRes: Int, val colorRes: Int) {
    LOW(0, R.string.priority_low, R.color.priority_low),
    NORMAL(1, R.string.priority_normal, R.color.priority_normal),
    HIGH(2, R.string.priority_high, R.color.priority_high),
    URGENT(3, R.string.priority_urgent, R.color.priority_urgent);

    companion object {
        fun fromKey(key: Int): Priority = values().firstOrNull { it.key == key } ?: NORMAL

        /** Accepts "low", "l", "1", "high", "h", "urgent", "u", "!"... */
        fun parse(text: String): Priority? = when (text.lowercase()) {
            "0", "l", "low" -> LOW
            "1", "n", "normal", "med", "medium" -> NORMAL
            "2", "h", "high" -> HIGH
            "3", "u", "urgent", "!" -> URGENT
            else -> null
        }
    }
}

enum class Recurrence(val key: Int, val labelRes: Int) {
    NONE(0, R.string.recurrence_none),
    DAILY(1, R.string.recurrence_daily),
    WEEKDAYS(2, R.string.recurrence_weekdays),
    WEEKLY(3, R.string.recurrence_weekly),
    MONTHLY(4, R.string.recurrence_monthly);

    companion object {
        fun fromKey(key: Int): Recurrence = values().firstOrNull { it.key == key } ?: NONE
    }
}

/** Dates are stored as epoch days (LocalDate.toEpochDay) so "due today" never depends on time zones. */
data class Task(
    val id: Long = 0,
    val title: String,
    val notes: String = "",
    val projectId: Long? = null,
    val priority: Priority = Priority.NORMAL,
    val dueDay: Long? = null,
    val recurrence: Recurrence = Recurrence.NONE,
    val done: Boolean = false,
    val completedDay: Long? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val tags: List<String> = emptyList(),
    /** Filled in by queries that join the project table. */
    val projectName: String? = null,
    val projectColor: Int? = null,
) {
    fun isOverdue(today: Long): Boolean = !done && dueDay != null && dueDay < today
}

data class Project(
    val id: Long = 0,
    val name: String,
    val color: Int,
    val archived: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
)

data class ProjectSummary(val project: Project, val total: Int, val done: Int, val overdue: Int) {
    val progress: Float get() = if (total == 0) 0f else done.toFloat() / total
}

/** Which tasks a list shows. [key] is used in intents and preferences. */
sealed class TaskFilter(val key: String) {
    object All : TaskFilter("all")
    object Today : TaskFilter("today")
    object Upcoming : TaskFilter("upcoming")
    object Overdue : TaskFilter("overdue")
    object Completed : TaskFilter("completed")
    object Inbox : TaskFilter("inbox")
    class ByProject(val projectId: Long) : TaskFilter("project")

    companion object {
        /**
         * Must be lazy: a plain `val` here is initialized inside TaskFilter's static initializer. If
         * `TaskFilter.All` is touched first, All's own initializer is still running at that point,
         * so the list would capture `null` for it (and fromKey would then crash).
         */
        val standard: List<TaskFilter> by lazy { listOf(All, Today, Upcoming, Overdue, Completed, Inbox) }

        fun fromKey(key: String?, projectId: Long = -1): TaskFilter =
            if (key == "project" && projectId > 0) ByProject(projectId)
            else standard.firstOrNull { it.key == key } ?: All
    }
}

enum class Sort(val key: String) {
    DUE("due"), PRIORITY("priority"), CREATED("created"), TITLE("title");

    companion object {
        fun fromKey(key: String?): Sort = values().firstOrNull { it.key == key } ?: DUE
    }
}

/** Dashboard numbers, computed by [com.example.planner.core.service.StatsCalculator]. */
class Stats(
    val total: Int,
    val open: Int,
    val done: Int,
    val overdue: Int,
    val dueToday: Int,
    val completionRate: Float,
    val streakDays: Int,
    /** Completed tasks per day, oldest first, last entry = today. */
    val completedLast7: IntArray,
    val busiestProject: String?,
)

/** A rule violation the UI can show next to the offending field. */
class ValidationException(val field: Field, val messageRes: Int) : Exception("Invalid $field") {
    enum class Field { TITLE, TAGS, DUE, RECURRENCE, PROJECT, PROJECT_NAME, BACKUP }
}
