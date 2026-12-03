package com.example.planner

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.time.LocalDateTime

/**
 * Keeps the stack trace of the last crash so it can be shown (and copied) on the next launch.
 * Phones without a computer attached have no other way to see logcat.
 */
object CrashLog {
    private fun file(context: Context) = File(context.filesDir, "last_crash.txt")

    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
                file(app).writeText("Planner ${BuildConfig.VERSION_NAME} (${BuildConfig.BUILD_TYPE}), Android ${Build.VERSION.RELEASE} " +
                    "(API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}\n${LocalDateTime.now()} on thread ${thread.name}\n\n$trace")
            }
            previous?.uncaughtException(thread, error)
        }
    }

    /** Shows the saved report once, with a Copy button. */
    fun showIfPresent(activity: Activity) {
        val f = file(activity)
        if (!f.isFile) return
        val report = runCatching { f.readText() }.getOrDefault("")
        f.delete()
        if (report.isBlank()) return
        val text = TextView(activity).apply {
            this.text = report
            setTextIsSelectable(true)
            textSize = 12f
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }
        AlertDialog.Builder(activity)
            .setTitle(R.string.crash_title)
            .setView(android.widget.ScrollView(activity).apply { addView(text) })
            .setPositiveButton(R.string.action_copy) { _, _ ->
                activity.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Planner crash", report))
                Toast.makeText(activity, R.string.crash_copied, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }
}
