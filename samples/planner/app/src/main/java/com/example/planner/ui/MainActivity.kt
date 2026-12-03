package com.example.planner.ui

import android.content.Intent
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.widget.TextView
import com.example.planner.R
import com.example.planner.core.model.TaskFilter
import com.example.planner.core.util.Dates
import com.example.planner.widget.ProgressRingView
import com.example.planner.widget.WeeklyChartView
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** Dashboard: greeting, counters, completion ring, streak and the 7-day chart. */
class MainActivity : BaseActivity() {
    private lateinit var ring: ProgressRingView
    private lateinit var chart: WeeklyChartView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        ring = findViewById(R.id.ring)
        chart = findViewById(R.id.chart)

        findViewById<android.view.View>(R.id.card_open).setOnClickListener { openList(TaskFilter.All) }
        findViewById<android.view.View>(R.id.card_today).setOnClickListener { openList(TaskFilter.Today) }
        findViewById<android.view.View>(R.id.card_overdue).setOnClickListener { openList(TaskFilter.Overdue) }
        findViewById<android.view.View>(R.id.btn_all).setOnClickListener { openList(null) }
        findViewById<android.view.View>(R.id.btn_projects).setOnClickListener { startActivity(Intent(this, ProjectsActivity::class.java)) }
        findViewById<android.view.View>(R.id.btn_search).setOnClickListener { startActivity(Intent(this, SearchActivity::class.java)) }
        findViewById<android.view.View>(R.id.btn_new_task).setOnClickListener { startActivity(TaskEditorActivity.newTask(this)) }
        if (savedInstanceState == null) com.example.planner.CrashLog.showIfPresent(this)
    }

    override fun refresh() {
        val hour = LocalTime.now().hour
        text(R.id.greeting, getString(when {
            hour < 12 -> R.string.greeting_morning
            hour < 18 -> R.string.greeting_afternoon
            else -> R.string.greeting_evening
        }))
        text(R.id.date, LocalDate.now().format(DateTimeFormatter.ofLocalizedDate(FormatStyle.FULL)))

        repo.stats { s ->
            if (isDestroyed) return@stats
            text(R.id.stat_open, s.open.toString())
            text(R.id.stat_today, s.dueToday.toString())
            text(R.id.stat_overdue, s.overdue.toString())
            findViewById<TextView>(R.id.stat_overdue).setTextColor(
                if (s.overdue > 0) getColor(com.example.planner.core.R.color.priority_urgent)
                else findViewById<TextView>(R.id.stat_open).currentTextColor)
            ring.setProgress(s.completionRate)
            text(R.id.streak, if (s.streakDays > 0) resources.getQuantityString(R.plurals.streak_days, s.streakDays, s.streakDays)
                else getString(R.string.no_streak))
            text(R.id.busiest, s.busiestProject?.let { getString(R.string.busiest_project, it) } ?: getString(R.string.no_busiest_project))
            chart.setData(s.completedLast7, Dates.lastSevenDayLabels())
        }
    }

    private fun text(id: Int, value: CharSequence) { findViewById<TextView>(id).text = value }

    private fun openList(filter: TaskFilter?) {
        startActivity(Intent(this, TaskListActivity::class.java).apply {
            if (filter != null) putExtra(TaskListActivity.EXTRA_FILTER, filter.key)
        })
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.main, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
        R.id.menu_search -> { startActivity(Intent(this, SearchActivity::class.java)); true }
        R.id.menu_settings -> { startActivity(Intent(this, SettingsActivity::class.java)); true }
        else -> super.onOptionsItemSelected(item)
    }
}
