package com.example.planner.ui

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.ListView
import android.widget.Spinner
import android.widget.TextView
import com.example.planner.R
import com.example.planner.core.model.Sort
import com.example.planner.core.model.Task
import com.example.planner.core.model.TaskFilter
import com.example.planner.core.util.Dates
import com.example.planner.widget.SwipeHelper

/** Filterable, sortable task list. Swipe right = done/undone, swipe left = delete (with undo). */
class TaskListActivity : BaseActivity() {
    private lateinit var adapter: TaskAdapter
    private lateinit var undo: UndoBar
    private lateinit var filterSpinner: Spinner
    private var filter: TaskFilter = TaskFilter.All
    /** Bumped on every reload so a slow, stale result never overwrites a newer one. */
    private var generation = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_task_list)
        undo = UndoBar(this)

        val projectId = intent.getLongExtra(EXTRA_PROJECT_ID, -1)
        filter = TaskFilter.fromKey(savedInstanceState?.getString(STATE_FILTER) ?: intent.getStringExtra(EXTRA_FILTER) ?: prefs.lastFilter,
            projectId)

        filterSpinner = findViewById(R.id.filter)
        if (filter is TaskFilter.ByProject) {
            filterSpinner.visibility = View.GONE
            title = intent.getStringExtra(EXTRA_TITLE) ?: getString(R.string.title_projects)
        } else {
            filterSpinner.adapter = ArrayAdapter.createFromResource(this, R.array.filters, android.R.layout.simple_spinner_dropdown_item)
            filterSpinner.setSelection(TaskFilter.standard.indexOfFirst { it.key == filter.key }.coerceAtLeast(0), false)
            filterSpinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    val f = TaskFilter.standard[position]
                    if (f.key != filter.key) {
                        filter = f
                        prefs.lastFilter = f.key
                        refresh()
                    }
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }

        adapter = TaskAdapter(this) { task, done -> setDone(task, done) }
        val list = findViewById<ListView>(R.id.list)
        list.adapter = adapter
        list.setOnItemClickListener { _, _, position, _ -> startActivity(TaskEditorActivity.edit(this, adapter.getItem(position).id)) }
        list.setOnItemLongClickListener { _, _, position, _ -> showRowMenu(adapter.getItem(position)); true }
        SwipeHelper.attach(list, object : SwipeHelper.Callback {
            override fun canSwipe(position: Int) = position < adapter.count
            override fun onSwiped(position: Int, toRight: Boolean) {
                if (position >= adapter.count) return
                val task = adapter.getItem(position)
                if (toRight) setDone(task, !task.done) else delete(task)
            }
        })
        if (!prefs.swipeHintShown) {
            prefs.swipeHintShown = true
            list.post { undo.show(getString(R.string.swipe_hint)) }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_FILTER, filter.key)
    }

    override fun refresh() {
        val gen = ++generation
        repo.tasks(filter, prefs.sort) { tasks ->
            if (gen != generation || isDestroyed) return@tasks
            adapter.setTasks(tasks)
            findViewById<TextView>(R.id.count).text = resources.getQuantityString(R.plurals.task_count, tasks.size, tasks.size)
            findViewById<View>(R.id.empty).visibility = if (tasks.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun setDone(task: Task, done: Boolean) {
        repo.setDone(task.id, done) { next ->
            when {
                next != null -> undo.show(getString(R.string.next_occurrence, Dates.relative(resources, next.dueDay!!)))
                done -> undo.show(getString(R.string.task_completed), getString(R.string.action_undo)) { repo.setDone(task.id, false) }
                else -> undo.show(getString(R.string.task_reopened))
            }
        }
    }

    private fun delete(task: Task) {
        repo.deleteTask(task.id) { removed ->
            if (removed != null) undo.show(getString(R.string.task_deleted), getString(R.string.action_undo)) { repo.restoreTask(removed) }
        }
    }

    private fun showRowMenu(task: Task) {
        AlertDialog.Builder(this)
            .setTitle(task.title)
            .setItems(arrayOf(getString(R.string.action_edit), getString(R.string.action_delete))) { _, which ->
                if (which == 0) startActivity(TaskEditorActivity.edit(this, task.id)) else delete(task)
            }
            .show()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.task_list, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        R.id.menu_add -> {
            val f = filter
            startActivity(TaskEditorActivity.newTask(this,
                projectId = (f as? TaskFilter.ByProject)?.projectId,
                dueDay = if (f == TaskFilter.Today) Dates.today() else null))
            true
        }
        R.id.menu_sort -> { chooseSort(); true }
        R.id.menu_clear_completed -> { confirmClearCompleted(); true }
        else -> super.onOptionsItemSelected(item)
    }

    private fun chooseSort() {
        val sorts = Sort.values()
        AlertDialog.Builder(this)
            .setTitle(R.string.action_sort)
            .setSingleChoiceItems(R.array.sorts, sorts.indexOf(prefs.sort)) { d, which ->
                prefs.sort = sorts[which]
                d.dismiss()
                refresh()
            }
            .show()
    }

    private fun confirmClearCompleted() {
        AlertDialog.Builder(this)
            .setMessage(R.string.confirm_clear_completed)
            .setPositiveButton(R.string.action_clear_completed) { _, _ ->
                repo.clearCompleted { n -> undo.show(getString(R.string.cleared_completed,
                    resources.getQuantityString(R.plurals.task_count, n, n))) }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    companion object {
        const val EXTRA_FILTER = "filter"
        const val EXTRA_PROJECT_ID = "project_id"
        const val EXTRA_TITLE = "title"
        private const val STATE_FILTER = "filter"

        fun forProject(context: Context, projectId: Long, name: String) = Intent(context, TaskListActivity::class.java)
            .putExtra(EXTRA_FILTER, "project").putExtra(EXTRA_PROJECT_ID, projectId).putExtra(EXTRA_TITLE, name)
    }
}
