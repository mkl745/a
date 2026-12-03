package com.mobilenative.buildengine.core.project

import com.mobilenative.buildengine.core.model.BuildType
import com.mobilenative.buildengine.core.util.CancellationToken
import com.mobilenative.buildengine.core.util.IO_BUFFER
import com.mobilenative.buildengine.core.util.copyTree
import com.mobilenative.buildengine.core.util.deleteRecursivelySafe
import com.mobilenative.buildengine.core.util.isInside
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipInputStream

/**
 * Imports a project (ZIP or folder) into an isolated workspace directory. Build output
 * folders and IDE metadata are skipped; archive entries are validated against path
 * traversal ("zip slip") and size bombs.
 */
class ProjectImporter(
    private val cancel: CancellationToken = CancellationToken(),
    private val maxTotalBytes: Long = 4L * 1024 * 1024 * 1024,
    private val maxEntries: Int = 200_000,
) {
    companion object {
        /** Directories never imported: generated outputs, caches, VCS and IDE metadata. */
        val SKIPPED_DIRS = setOf(".git", ".gradle", ".idea", "build", ".dart_tool", ".kotlin", ".cxx", ".externalNativeBuild",
            "__MACOSX", ".fvm", ".pub-cache", "node_modules")

        /**
         * True for files below a generated/IDE directory. Directories inside a source set
         * (anything under a `src/` segment) are never skipped: `com/example/build/` is a package.
         */
        fun isSkipped(relativePath: String): Boolean {
            val dirs = relativePath.trim('/').split('/').dropLast(1)
            for (d in dirs) {
                if (d == "src") return false
                if (d in SKIPPED_DIRS) return true
            }
            return false
        }

        /** Same rule for a directory given by its project-relative path. */
        fun isSkippedDir(relativeDirPath: String): Boolean = isSkipped(relativeDirPath.trim('/') + "/x")
    }

    fun importZip(input: InputStream, dest: File): File {
        deleteRecursivelySafe(dest)
        dest.mkdirs()
        var total = 0L
        var count = 0
        val buf = ByteArray(IO_BUFFER)
        ZipInputStream(input.buffered(IO_BUFFER)).use { zin ->
            while (true) {
                cancel.throwIfCancelled()
                val e = zin.nextEntry ?: break
                if (++count > maxEntries) throw IOException("Archive has too many entries (> $maxEntries)")
                val name = e.name.replace('\\', '/').trimStart('/')
                if (name.isEmpty() || isSkipped(name.trimEnd('/') + if (e.isDirectory) "/x" else "")) continue
                val out = File(dest, name)
                if (!isInside(dest, out)) throw IOException("Unsafe path in archive: ${e.name}")
                if (e.isDirectory) { out.mkdirs(); continue }
                out.parentFile?.mkdirs()
                out.outputStream().use { os ->
                    while (true) {
                        val n = zin.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > maxTotalBytes) throw IOException("Archive expands beyond ${maxTotalBytes / (1024 * 1024)} MB")
                        os.write(buf, 0, n)
                    }
                }
            }
        }
        return unwrapSingleRoot(dest)
    }

    fun importFolder(src: File, dest: File): File {
        if (!src.isDirectory) throw IOException("Not a directory: $src")
        deleteRecursivelySafe(dest)
        copyTree(src, dest, cancel) { f -> !(f.isDirectory && isSkippedDir(f.relativeTo(src).invariantSeparatorsPath)) }
        return unwrapSingleRoot(dest)
    }

    /** GitHub-style archives wrap everything in one folder; return the real project root. */
    private fun unwrapSingleRoot(dir: File): File {
        var cur = dir
        repeat(3) {
            val children = cur.listFiles()?.filterNot { it.name.startsWith(".") || it.name == "__MACOSX" }.orEmpty()
            if (children.size == 1 && children[0].isDirectory && ProjectDetector.detect(cur) == null) cur = children[0] else return cur
        }
        return cur
    }
}

data class DetectedProject(val root: File, val type: BuildType, val reason: String)

object ProjectDetector {
    private val gradleMarkers = listOf("settings.gradle.kts", "settings.gradle", "build.gradle.kts", "build.gradle")

    fun detect(dir: File): DetectedProject? {
        if (File(dir, "pubspec.yaml").isFile) {
            val pubspec = File(dir, "pubspec.yaml").readText()
            if (Regex("""(?m)^\s+sdk:\s*flutter\s*$""").containsMatchIn(pubspec) || File(dir, "android").isDirectory) {
                return DetectedProject(dir, BuildType.FLUTTER, "pubspec.yaml with Flutter SDK dependency")
            }
        }
        if (gradleMarkers.any { File(dir, it).isFile }) {
            return DetectedProject(dir, BuildType.KOTLIN_ANDROID, "Gradle build files")
        }
        if (File(dir, "src/main/AndroidManifest.xml").isFile) {
            return DetectedProject(dir, BuildType.KOTLIN_ANDROID, "Android module layout")
        }
        return null
    }

    /** Searches up to [depth] levels below [dir] for a project root. */
    fun find(dir: File, depth: Int = 3): DetectedProject? {
        detect(dir)?.let { return it }
        if (depth == 0) return null
        dir.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") && it.name !in ProjectImporter.SKIPPED_DIRS }
            ?.sortedBy { it.name }?.forEach { child -> find(child, depth - 1)?.let { return it } }
        return null
    }
}
