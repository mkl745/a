package com.example.planner.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import com.example.planner.R

/** Live search using core's query language: words, "phrases", #tag, p:high, in:project, due:week, is:done. */
class SearchActivity : BaseActivity() {
    private lateinit var adapter: TaskAdapter
    private lateinit var query: EditText
    private lateinit var status: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val runSearch = Runnable { search() }
    private var generation = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_search)
        query = findViewById(R.id.query)
        status = findViewById(R.id.status)
        adapter = TaskAdapter(this) { task, done -> repo.setDone(task.id, done) }
        val list = findViewById<ListView>(R.id.list)
        list.adapter = adapter
        list.setOnItemClickListener { _, _, pos, _ -> startActivity(TaskEditorActivity.edit(this, adapter.getItem(pos).id)) }

        query.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                handler.removeCallbacks(runSearch)
                handler.postDelayed(runSearch, 200)
            }
        })
        query.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                handler.removeCallbacks(runSearch)
                search()
                getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(v.windowToken, 0)
                true
            } else false
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(runSearch)
        super.onDestroy()
    }

    override fun refresh() = search()

    private fun search() {
        val text = query.text.toString()
        val gen = ++generation
        repo.search(text) { (q, tasks) ->
            if (gen != generation || isDestroyed) return@search
            adapter.setTasks(tasks)
            status.text = when {
                q.unknown.isNotEmpty() -> getString(R.string.search_unknown, q.unknown.joinToString(" "))
                q.isEmpty -> getString(R.string.empty_search)
                else -> getString(R.string.search_results, resources.getQuantityString(R.plurals.task_count, tasks.size, tasks.size))
            }
        }
    }
}
