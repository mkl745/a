package com.example.planner

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.time.LocalDateTime
import kotlin.system.exitProcess

/**
 * On an uncaught exception: saves the stack trace and opens [CrashActivity] (in its own ":crash" process)
 * so the report is on screen immediately, with Copy and Share buttons. Phones without a computer
 * attached have no other way to see logcat.
 */
object CrashLog {
    fun file(context: Context) = File(context.filesDir, "last_crash.txt")

    fun install(context: Context) {
        val app = context.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
                file(app).writeText("Planner ${BuildConfig.VERSION_NAME} (${BuildConfig.BUILD_TYPE}), Android ${Build.VERSION.RELEASE} " +
                    "(API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}\n${LocalDateTime.now()} on thread ${thread.name}\n\n$trace")
                app.startActivity(Intent(app, CrashActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                Process.killProcess(Process.myPid())
                exitProcess(10)
            } catch (t: Throwable) {
                previous?.uncaughtException(thread, error)
            }
        }
    }
}

/** Shows the saved crash report. Runs in a separate process, so it works even if the app's state is broken. */
class CrashActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val report = runCatching { CrashLog.file(this).readText() }.getOrDefault("No crash report was saved.")
        val density = resources.displayMetrics.density
        val pad = (16 * density).toInt()
        val text = TextView(this).apply {
            this.text = report
            setTextIsSelectable(true)
            textSize = 12f
            typeface = Typeface.MONOSPACE
        }
        val copy = Button(this).apply {
            setText(R.string.action_copy)
            setOnClickListener {
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Planner crash", report))
                Toast.makeText(this@CrashActivity, R.string.crash_copied, Toast.LENGTH_SHORT).show()
            }
        }
        val share = Button(this).apply {
            setText(R.string.action_share_report)
            setOnClickListener {
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_SUBJECT, getString(R.string.crash_title)).putExtra(Intent.EXTRA_TEXT, report), null))
            }
        }
        val restart = Button(this).apply {
            setText(R.string.action_restart)
            setOnClickListener {
                startActivity(packageManager.getLaunchIntentForPackage(packageName)!!.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK))
                finish()
            }
        }
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            listOf(copy, share, restart).forEach { addView(it, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)) }
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            addView(TextView(context).apply { setText(R.string.crash_title); textSize = 20f; setTypeface(typeface, Typeface.BOLD) })
            addView(buttons)
            addView(ScrollView(context).apply { addView(text) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        }
        com.example.planner.ui.Insets.padForSystemBars(root)
        setContentView(root)
    }
}
