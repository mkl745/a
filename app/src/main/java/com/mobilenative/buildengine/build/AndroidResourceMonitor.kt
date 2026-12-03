package com.mobilenative.buildengine.build

import android.app.ActivityManager
import android.content.Context
import android.os.StatFs
import com.mobilenative.buildengine.core.process.ResourceMonitor
import java.io.File

/** Memory/storage figures as Android sees them (includes memory used by other apps). */
class AndroidResourceMonitor(context: Context) : ResourceMonitor {
    private val am = context.getSystemService(ActivityManager::class.java)

    private fun info() = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }

    override fun availableMemoryBytes(): Long = info().availMem

    override fun totalMemoryBytes(): Long = info().totalMem

    override fun isLowMemory(): Boolean = info().let { it.lowMemory || it.availMem < it.threshold + 64L * 1024 * 1024 }

    override fun availableStorageBytes(dir: File): Long {
        var d: File? = dir
        while (d != null && !d.exists()) d = d.parentFile
        return runCatching { StatFs((d ?: dir).path).availableBytes }.getOrDefault(dir.usableSpace)
    }
}
