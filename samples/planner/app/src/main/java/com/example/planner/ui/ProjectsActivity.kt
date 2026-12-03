package com.example.planner.ui

import android.app.AlertDialog
import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ImageView
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.TextView
import com.example.planner.R
import com.example.planner.core.model.Project
import com.example.planner.core.model.ProjectSummary
import com.example.planner.core.model.ValidationException
import com.example.planner.core.R as CoreR

/** Projects with progress bars; tap to see the project's tasks, long-press to edit or delete. */
class ProjectsActivity : BaseActivity() {
    private val adapter = SummaryAdapter()

    private val palette by lazy {
        intArrayOf(CoreR.color.project_teal, CoreR.color.project_indigo, CoreR.color.project_pink,
            CoreR.color.project_amber, CoreR.color.project_green, CoreR.color.project_slate).map { getColor(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_projects)
        val list = findViewById<ListView>(R.id.list)
        list.adapter = adapter
        list.setOnItemClickListener { _, _, pos, _ ->
            val p = adapter.getItem(pos).project
            startActivity(TaskListActivity.forProject(this, p.id, p.name))
        }
        list.setOnItemLongClickListener { _, _, pos, _ -> edit(adapter.getItem(pos).project); true }
    }

    override fun refresh() {
        repo.projects { items ->
            if (isDestroyed) return@projects
            adapter.items = items
            adapter.notifyDataSetChanged()
            findViewById<View>(R.id.empty).visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun edit(existing: Project?) {
        val view = layoutInflater.inflate(R.layout.dialog_project, null)
        val name = view.findViewById<EditText>(R.id.name)
        val color = view.findViewById<Spinner>(R.id.color)
        color.adapter = ArrayAdapter.createFromResource(this, R.array.project_color_names, android.R.layout.simple_spinner_dropdown_item)
        if (existing != null) {
            name.setText(existing.name)
            color.setSelection(palette.indexOf(existing.color).coerceAtLeast(0))
        } else {
            color.setSelection(adapter.count % palette.size)
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(existing?.name ?: getString(R.string.action_new_project))
            .setView(view)
            .setPositiveButton(R.string.action_save, null)
            .setNegativeButton(R.string.action_cancel, null)
        if (existing != null) builder.setNeutralButton(R.string.action_delete) { _, _ -> confirmDelete(existing) }
        val dialog = builder.create()
        dialog.setOnShowListener {
            // Replace the auto-dismissing click handler so validation errors keep the dialog open.
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val project = (existing ?: Project(name = "", color = 0))
                    .copy(name = name.text.toString(), color = palette[color.selectedItemPosition.coerceAtLeast(0)])
                repo.saveProject(project, { dialog.dismiss() }, { e ->
                    if (e is ValidationException) name.error = getString(e.messageRes) else throw RuntimeException(e)
                })
            }
        }
        dialog.show()
    }

    private fun confirmDelete(project: Project) {
        AlertDialog.Builder(this)
            .setMessage(getString(R.string.confirm_delete_project, project.name))
            .setPositiveButton(R.string.action_delete) { _, _ -> repo.deleteProject(project.id) }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.projects, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == R.id.menu_add_project) { edit(null); return true }
        return super.onOptionsItemSelected(item)
    }

    private inner class SummaryAdapter : BaseAdapter() {
        var items: List<ProjectSummary> = emptyList()
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = items[position].project.id
        override fun hasStableIds() = true

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = convertView ?: LayoutInflater.from(parent.context).inflate(R.layout.item_project, parent, false)
            val s = items[position]
            val tint = ColorStateList.valueOf(s.project.color)
            v.findViewById<ImageView>(R.id.dot).imageTintList = tint
            v.findViewById<TextView>(R.id.name).text = s.project.name
            v.findViewById<TextView>(R.id.percent).text = "${Math.round(s.progress * 100)}%"
            v.findViewById<ProgressBar>(R.id.progress).apply {
                progress = (s.progress * max).toInt()
                progressTintList = tint
            }
            val open = s.total - s.done
            val parts = mutableListOf(resources.getQuantityString(R.plurals.task_count, s.total, s.total))
            if (open > 0) parts += "$open ${getString(R.string.stat_open).lowercase()}"
            if (s.overdue > 0) parts += "${s.overdue} ${getString(R.string.stat_overdue).lowercase()}"
            v.findViewById<TextView>(R.id.summary).text = parts.joinToString("  ·  ")
            return v
        }
    }
}
