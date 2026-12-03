package com.example.planner.ui

import android.app.AlertDialog
import android.app.DatePickerDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.example.planner.R
import com.example.planner.core.model.Priority
import com.example.planner.core.model.Project
import com.example.planner.core.model.Recurrence
import com.example.planner.core.model.Task
import com.example.planner.core.model.ValidationException
import com.example.planner.core.service.Validator
import com.example.planner.core.util.Dates
import java.time.LocalDate
import com.example.planner.core.R as CoreR

/** Create or edit a task. Business rules live in core's Validator; errors are shown on the offending field. */
class TaskEditorActivity : BaseActivity() {
    private lateinit var titleView: EditText
    private lateinit var notesView: EditText
    private lateinit var tagsView: EditText
    private lateinit var prioritySpinner: Spinner
    private lateinit var projectSpinner: Spinner
    private lateinit var repeatSpinner: Spinner
    private lateinit var dueView: TextView
    private lateinit var repeatError: TextView

    private var taskId = 0L
    private var original: Task? = null
    private var dueDay: Long? = null
    private var projectId: Long? = null
    private var projects: List<Project> = emptyList()
    private var saving = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_task_editor)
        titleView = findViewById(R.id.title)
        notesView = findViewById(R.id.notes)
        tagsView = findViewById(R.id.tags)
        prioritySpinner = findViewById(R.id.priority)
        projectSpinner = findViewById(R.id.project)
        repeatSpinner = findViewById(R.id.repeat)
        dueView = findViewById(R.id.due)
        repeatError = findViewById(R.id.repeat_error)

        prioritySpinner.adapter = labels(Priority.values().map { getString(it.labelRes) })
        repeatSpinner.adapter = labels(Recurrence.values().map { getString(it.labelRes) })

        taskId = intent.getLongExtra(EXTRA_TASK_ID, 0)
        setTitle(if (taskId == 0L) R.string.title_new_task else R.string.title_edit_task)

        if (savedInstanceState != null) {
            dueDay = savedInstanceState.getLong(STATE_DUE, NONE).takeIf { it != NONE }
            projectId = savedInstanceState.getLong(STATE_PROJECT, NONE).takeIf { it != NONE }
            updateDue()
        } else if (taskId != 0L) {
            repo.task(taskId) { t ->
                if (t == null) { finish(); return@task }
                original = t
                titleView.setText(t.title)
                notesView.setText(t.notes)
                tagsView.setText(t.tags.joinToString(", "))
                prioritySpinner.setSelection(Priority.values().indexOf(t.priority))
                repeatSpinner.setSelection(Recurrence.values().indexOf(t.recurrence))
                dueDay = t.dueDay
                projectId = t.projectId
                updateDue()
                selectProject()
            }
        } else {
            prioritySpinner.setSelection(Priority.values().indexOf(Priority.NORMAL))
            dueDay = intent.getLongExtra(EXTRA_DUE, NONE).takeIf { it != NONE }
            projectId = intent.getLongExtra(EXTRA_PROJECT, NONE).takeIf { it != NONE }
            updateDue()
        }
        if (taskId != 0L && savedInstanceState != null) repo.task(taskId) { original = it }

        repo.projectList { list ->
            projects = list
            projectSpinner.adapter = labels(listOf(getString(CoreR.string.inbox)) + list.map { it.name })
            selectProject()
        }
        projectSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, position: Int, id: Long) {
                if (projects.isNotEmpty() || position == 0) projectId = if (position == 0) null else projects[position - 1].id
            }
            override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
        }

        findViewById<View>(R.id.pick_date).setOnClickListener { pickDate() }
        findViewById<View>(R.id.clear_date).setOnClickListener { dueDay = null; updateDue() }
        findViewById<View>(R.id.save).setOnClickListener { save() }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putLong(STATE_DUE, dueDay ?: NONE)
        outState.putLong(STATE_PROJECT, projectId ?: NONE)
    }

    private fun labels(items: List<String>) = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, items)

    private fun selectProject() {
        if (projectSpinner.adapter == null) return
        val idx = projects.indexOfFirst { it.id == projectId }
        projectSpinner.setSelection(if (idx >= 0) idx + 1 else 0)
    }

    private fun updateDue() {
        val d = dueDay
        dueView.text = if (d == null) getString(R.string.no_due_date) else "${Dates.relative(resources, d)}  ·  ${Dates.format(d)}"
        findViewById<View>(R.id.clear_date).visibility = if (d == null) View.GONE else View.VISIBLE
        repeatError.visibility = View.GONE
    }

    private fun pickDate() {
        val date = LocalDate.ofEpochDay(dueDay ?: Dates.today())
        DatePickerDialog(this, { _, y, m, d ->
            dueDay = LocalDate.of(y, m + 1, d).toEpochDay()
            updateDue()
        }, date.year, date.monthValue - 1, date.dayOfMonth).show()
    }

    private fun save() {
        if (saving) return
        titleView.error = null
        tagsView.error = null
        repeatError.visibility = View.GONE

        val base = original ?: Task(title = "")
        val task = base.copy(
            id = taskId,
            title = titleView.text.toString(),
            notes = notesView.text.toString(),
            tags = Validator.parseTags(tagsView.text.toString()),
            priority = Priority.values()[prioritySpinner.selectedItemPosition.coerceAtLeast(0)],
            recurrence = Recurrence.values()[repeatSpinner.selectedItemPosition.coerceAtLeast(0)],
            dueDay = dueDay,
            projectId = projectId,
        )
        saving = true
        repo.saveTask(task, { _ ->
            saving = false
            Toast.makeText(this, R.string.task_saved, Toast.LENGTH_SHORT).show()
            finish()
        }, { error ->
            saving = false
            if (error !is ValidationException) throw RuntimeException(error)
            val message = getString(error.messageRes)
            when (error.field) {
                ValidationException.Field.TITLE -> { titleView.error = message; titleView.requestFocus() }
                ValidationException.Field.TAGS -> { tagsView.error = message; tagsView.requestFocus() }
                ValidationException.Field.DUE, ValidationException.Field.RECURRENCE -> {
                    repeatError.text = message
                    repeatError.visibility = View.VISIBLE
                }
                else -> Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            }
        })
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        if (taskId != 0L) menuInflater.inflate(R.menu.editor, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == R.id.menu_delete) {
            AlertDialog.Builder(this)
                .setMessage(getString(R.string.confirm_delete_task, titleView.text))
                .setPositiveButton(R.string.action_delete) { _, _ -> repo.deleteTask(taskId) { finish() } }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    companion object {
        private const val EXTRA_TASK_ID = "task_id"
        private const val EXTRA_DUE = "due"
        private const val EXTRA_PROJECT = "project"
        private const val STATE_DUE = "due"
        private const val STATE_PROJECT = "project"
        private const val NONE = Long.MIN_VALUE

        fun newTask(context: Context, projectId: Long? = null, dueDay: Long? = null) =
            Intent(context, TaskEditorActivity::class.java).apply {
                if (projectId != null) putExtra(EXTRA_PROJECT, projectId)
                if (dueDay != null) putExtra(EXTRA_DUE, dueDay)
            }

        fun edit(context: Context, id: Long) = Intent(context, TaskEditorActivity::class.java).putExtra(EXTRA_TASK_ID, id)
    }
}
