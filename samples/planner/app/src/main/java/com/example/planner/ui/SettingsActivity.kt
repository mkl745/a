package com.example.planner.ui

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import com.example.planner.BuildConfig
import com.example.planner.Prefs
import com.example.planner.R
import com.example.planner.core.model.Sort
import com.example.planner.core.model.ValidationException
import java.time.LocalDate
import java.util.concurrent.Executors

/** Theme, default sort, JSON backup through the Storage Access Framework, sample data, about. */
class SettingsActivity : BaseActivity() {
    private val fileIo = Executors.newSingleThreadExecutor()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)

        val theme = findViewById<RadioGroup>(R.id.theme)
        theme.check(when (prefs.theme) {
            Prefs.Theme.SYSTEM -> R.id.theme_system
            Prefs.Theme.LIGHT -> R.id.theme_light
            Prefs.Theme.DARK -> R.id.theme_dark
        })
        theme.setOnCheckedChangeListener { _, id ->
            val chosen = when (id) {
                R.id.theme_light -> Prefs.Theme.LIGHT
                R.id.theme_dark -> Prefs.Theme.DARK
                else -> Prefs.Theme.SYSTEM
            }
            if (chosen != prefs.theme) { prefs.theme = chosen; recreate() }
        }

        val sort = findViewById<Spinner>(R.id.sort)
        sort.adapter = ArrayAdapter.createFromResource(this, R.array.sorts, android.R.layout.simple_spinner_dropdown_item)
        sort.setSelection(Sort.values().indexOf(prefs.sort), false)
        sort.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, position: Int, id: Long) { prefs.sort = Sort.values()[position] }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }

        findViewById<View>(R.id.export).setOnClickListener {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("application/json").putExtra(Intent.EXTRA_TITLE, "planner-${LocalDate.now()}.json"), REQUEST_EXPORT)
        }
        findViewById<View>(R.id.import_file).setOnClickListener {
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*").putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/json", "text/plain", "application/octet-stream")),
                REQUEST_IMPORT)
        }
        findViewById<TextView>(R.id.share).setOnClickListener {
            repo.exportJson { json ->
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("application/json")
                    .putExtra(Intent.EXTRA_SUBJECT, getString(R.string.backup_subject)).putExtra(Intent.EXTRA_TEXT, json), null))
            }
        }
        findViewById<View>(R.id.sample).setOnClickListener {
            repo.seedSampleData { n -> toast(getString(R.string.sample_added, resources.getQuantityString(R.plurals.task_count, n, n))) }
        }
        findViewById<View>(R.id.clear_completed).setOnClickListener {
            AlertDialog.Builder(this)
                .setMessage(R.string.confirm_clear_completed)
                .setPositiveButton(R.string.action_clear_completed) { _, _ ->
                    repo.clearCompleted { n -> toast(getString(R.string.cleared_completed, resources.getQuantityString(R.plurals.task_count, n, n))) }
                }
                .setNegativeButton(R.string.action_cancel, null)
                .show()
        }
        findViewById<TextView>(R.id.about).text =
            getString(R.string.about_text, BuildConfig.VERSION_NAME, BuildConfig.BUILD_TYPE, BuildConfig.BUILT_WITH)
    }

    override fun onDestroy() {
        fileIo.shutdown()
        super.onDestroy()
    }

    @Deprecated("Framework Activity API; this sample avoids AndroidX on purpose")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        when (requestCode) {
            REQUEST_EXPORT -> export(uri)
            REQUEST_IMPORT -> import(uri)
        }
    }

    private fun export(uri: Uri) {
        repo.exportJson { json ->
            fileIo.execute {
                val error = runCatching {
                    contentResolver.openOutputStream(uri, "wt")!!.use { it.write(json.toByteArray(Charsets.UTF_8)) }
                }.exceptionOrNull()
                runOnUiThread {
                    toast(if (error == null) getString(R.string.export_done) else getString(R.string.export_failed, error.message ?: error.toString()))
                }
            }
        }
    }

    private fun import(uri: Uri) {
        fileIo.execute {
            val result = runCatching {
                contentResolver.openInputStream(uri)!!.use { input ->
                    // Backups are small; refuse anything absurd instead of exhausting memory.
                    val bytes = input.readBytes()
                    require(bytes.size < 16 * 1024 * 1024) { "file too large" }
                    String(bytes, Charsets.UTF_8)
                }
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                result.fold({ text -> confirmImport(uri, text) }, { e -> toast(getString(R.string.import_failed, e.message ?: e.toString())) })
            }
        }
    }

    private fun confirmImport(uri: Uri, text: String) {
        val name = uri.lastPathSegment?.substringAfterLast('/') ?: "backup"
        val run = { replace: Boolean ->
            repo.importJson(text, replace, { n ->
                toast(getString(R.string.import_done, resources.getQuantityString(R.plurals.task_count, n, n)))
            }, { e ->
                toast(if (e is ValidationException) getString(e.messageRes) else getString(R.string.import_failed, e.message ?: e.toString()))
            })
        }
        AlertDialog.Builder(this)
            .setTitle(getString(R.string.import_title, name))
            .setMessage(R.string.import_message)
            .setPositiveButton(R.string.import_merge) { _, _ -> run(false) }
            .setNeutralButton(R.string.import_replace) { _, _ -> run(true) }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    companion object {
        private const val REQUEST_EXPORT = 1
        private const val REQUEST_IMPORT = 2
    }
}
