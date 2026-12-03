package com.mobilenative.buildengine

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import com.mobilenative.buildengine.build.AndroidResourceMonitor
import com.mobilenative.buildengine.build.BuildRepository
import com.mobilenative.buildengine.project.ProjectStore
import com.mobilenative.buildengine.toolchain.EmbeddedToolchain
import com.mobilenative.buildengine.core.engine.BuildManager
import java.io.File

/** Process-wide singletons. Kept deliberately small: no DI framework. */
class MnbeApplication : Application() {
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(this)
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(BUILD_CHANNEL, getString(R.string.notification_channel_builds), NotificationManager.IMPORTANCE_LOW)
        )
    }

    companion object {
        const val BUILD_CHANNEL = "builds"
    }
}

class AppGraph(val app: Application) {
    val monitor = AndroidResourceMonitor(app)

    /** Root for all build state that must not be backed up or wiped as "cache". */
    private val dataRoot: File = app.noBackupFilesDir

    val toolchain = EmbeddedToolchain(app, File(dataRoot, "toolchain"), monitor)

    val projects = ProjectStore(app, File(app.filesDir, "projects"))

    /**
     * Build outputs. App-specific external storage is reachable over USB / from file managers
     * (Android/data/<package>/files/outputs) without any storage permission.
     */
    val outputsRoot: File = File(app.getExternalFilesDir(null) ?: app.filesDir, "outputs")
    val workRoot = File(dataRoot, "work")
    val engineCache = File(dataRoot, "engine-cache")
    val keysDir = File(app.filesDir, "keys")
    val keystoresDir = File(app.filesDir, "keystores")

    val buildManager = BuildManager(
        toolchainProvider = { toolchain.requireToolchain(engineCache) },
        monitor = monitor,
        keysDir = keysDir,
    )

    val buildRepository = BuildRepository()
}

val Application.graph: AppGraph get() = (this as MnbeApplication).graph
