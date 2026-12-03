package com.mobilenative.buildengine.build

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.mobilenative.buildengine.MnbeApplication
import com.mobilenative.buildengine.R
import com.mobilenative.buildengine.core.model.BuildListener
import com.mobilenative.buildengine.core.model.BuildRequest
import com.mobilenative.buildengine.core.model.Diagnostic
import com.mobilenative.buildengine.core.model.LogLevel
import com.mobilenative.buildengine.graph
import com.mobilenative.buildengine.ui.MainActivity
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Runs one build in the foreground so Android does not kill the compiler processes when the
 * user switches apps. The build itself is executed by the shared BuildManager on a
 * dedicated background thread; this service only provides lifecycle and notifications.
 */
class BuildService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            application.graph.buildManager.cancel()
            return START_NOT_STICKY
        }
        val job = pending.getAndSet(null)
        if (job == null) {
            // Restarted by the system without a request: nothing to resume.
            stopSelf(startId)
            return START_NOT_STICKY
        }
        startInForeground(notification("Building ${job.projectName}", 0f, ongoing = true))
        val graph = application.graph
        val repo = graph.buildRepository
        val nm = getSystemService(NotificationManager::class.java)
        thread(name = "mnbe-build", priority = Thread.NORM_PRIORITY) {
            var lastNotified = 0L
            val listener = object : BuildListener {
                override fun onLog(level: LogLevel, message: String) = repo.log(level, message)
                override fun onProgress(fraction: Float, stage: String) {
                    repo.progress(fraction, stage)
                    val now = System.currentTimeMillis()
                    if (now - lastNotified > 1000) {
                        lastNotified = now
                        nm.notify(NOTIFICATION_ID, notification("${job.projectName}: $stage", fraction, ongoing = true))
                    }
                }
                override fun onDiagnostic(diagnostic: Diagnostic) = repo.diagnostic(diagnostic)
            }
            val result = graph.buildManager.build(job.request, listener)
            repo.finish(result)
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            val text = when {
                result.success -> "${job.projectName}: build successful"
                result.cancelled -> "${job.projectName}: build cancelled"
                else -> "${job.projectName}: build failed – ${result.failureMessage.orEmpty().take(120)}"
            }
            nm.notify(RESULT_NOTIFICATION_ID, notification(text, null, ongoing = false))
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    private fun startInForeground(n: Notification) {
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, n, type)
    }

    private fun notification(text: String, fraction: Float?, ongoing: Boolean): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val b = NotificationCompat.Builder(this, MnbeApplication.BUILD_CHANNEL)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
        if (fraction != null) b.setProgress(1000, (fraction * 1000).toInt(), fraction <= 0f)
        if (ongoing) {
            val cancel = PendingIntent.getService(this, 1, Intent(this, BuildService::class.java).setAction(ACTION_CANCEL),
                PendingIntent.FLAG_IMMUTABLE)
            b.addAction(0, "Cancel", cancel)
        }
        return b.build()
    }

    data class Job(val projectName: String, val request: BuildRequest)

    companion object {
        private const val NOTIFICATION_ID = 1
        private const val RESULT_NOTIFICATION_ID = 2
        private const val ACTION_CANCEL = "com.mobilenative.buildengine.CANCEL"
        private val pending = AtomicReference<Job?>(null)

        /** Returns false when a build is already running. */
        fun start(context: Context, job: Job): Boolean {
            val graph = (context.applicationContext as MnbeApplication).graph
            if (graph.buildManager.isBuilding || graph.buildRepository.status.value.running) return false
            graph.buildRepository.start(job.projectName)
            pending.set(job)
            context.startForegroundService(Intent(context, BuildService::class.java))
            return true
        }

        fun cancel(context: Context) {
            (context.applicationContext as MnbeApplication).graph.buildManager.cancel()
        }
    }
}
