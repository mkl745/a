package com.mobilenative.buildengine.project

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.mobilenative.buildengine.core.model.BuildType
import com.mobilenative.buildengine.core.project.ProjectDetector
import com.mobilenative.buildengine.core.project.ProjectImporter
import com.mobilenative.buildengine.core.util.CancellationToken
import com.mobilenative.buildengine.core.util.IO_BUFFER
import com.mobilenative.buildengine.core.util.Json
import com.mobilenative.buildengine.core.util.deleteRecursivelySafe
import com.mobilenative.buildengine.core.util.str
import java.io.File
import java.io.IOException

/** A project copied into the app's private storage (an isolated, writable workspace). */
data class StoredProject(
    val id: String,
    val name: String,
    /** Detected project root inside the workspace. */
    val root: File,
    val detectedType: BuildType?,
    val source: String,
)

/**
 * Imports projects from a ZIP file or a folder picked with the Storage Access Framework.
 * Each import is copied to `<base>/<id>/src`, so builds never write into the user's files
 * and every project has its own working directory.
 */
class ProjectStore(private val context: Context, private val base: File) {

    fun list(): List<StoredProject> = base.listFiles()?.filter { it.isDirectory }?.mapNotNull { load(it) }
        ?.sortedByDescending { File(File(base, it.id), "project.json").lastModified() }.orEmpty()

    private fun load(dir: File): StoredProject? {
        val meta = File(dir, "project.json").takeIf { it.isFile } ?: return null
        val m = runCatching { Json.parseObject(meta.readText()) }.getOrNull() ?: return null
        val root = File(dir, m.str("root") ?: return null)
        if (!root.isDirectory) return null
        return StoredProject(dir.name, m.str("name") ?: dir.name, root,
            m.str("type")?.let { t -> BuildType.entries.firstOrNull { it.name == t } }, m.str("source") ?: "")
    }

    fun delete(project: StoredProject) {
        deleteRecursivelySafe(File(base, project.id))
    }

    fun importZip(uri: Uri, cancel: CancellationToken): StoredProject {
        val name = displayName(uri)?.removeSuffix(".zip")?.removeSuffix(".ZIP") ?: "project"
        return import(name, "ZIP: ${displayName(uri) ?: uri}") { dest ->
            val input = context.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open $uri")
            input.use { ProjectImporter(cancel).importZip(it, dest) }
        }
    }

    fun importTree(treeUri: Uri, cancel: CancellationToken): StoredProject {
        val rootDoc = DocumentsContract.getTreeDocumentId(treeUri)
        val name = queryName(DocumentsContract.buildDocumentUriUsingTree(treeUri, rootDoc)) ?: "project"
        return import(name, "Folder: $name") { dest ->
            deleteRecursivelySafe(dest)
            dest.mkdirs()
            copyTree(treeUri, rootDoc, dest, "", cancel, longArrayOf(0))
            dest
        }
    }

    private fun import(name: String, source: String, copy: (File) -> File): StoredProject {
        base.mkdirs()
        val slug = name.replace(Regex("[^A-Za-z0-9._-]+"), "_").trim('_').ifEmpty { "project" }.take(48)
        var id = slug
        var i = 2
        while (File(base, id).exists()) id = "$slug-${i++}"
        val dir = File(base, id)
        try {
            val imported = copy(File(dir, "src"))
            val detected = ProjectDetector.find(imported)
                ?: throw IOException("No Android (Gradle) or Flutter project found in $name. " +
                    "Expected settings.gradle(.kts)/build.gradle(.kts) or pubspec.yaml.")
            val rel = detected.root.relativeTo(dir).path
            File(dir, "project.json").writeText(Json.write(mapOf(
                "name" to name, "root" to rel, "type" to detected.type.name, "source" to source,
                "importedAt" to System.currentTimeMillis()), 2))
            return StoredProject(id, name, detected.root, detected.type, source)
        } catch (t: Throwable) {
            deleteRecursivelySafe(dir)
            throw t
        }
    }

    private fun copyTree(tree: Uri, docId: String, dest: File, rel: String, cancel: CancellationToken, total: LongArray) {
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
        val cols = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE)
        val entries = ArrayList<Triple<String, String, String>>()
        context.contentResolver.query(children, cols, null, null, null)?.use { c ->
            while (c.moveToNext()) entries += Triple(c.getString(0), c.getString(1) ?: continue, c.getString(2) ?: "")
        }
        for ((id, name, mime) in entries) {
            cancel.throwIfCancelled()
            if (name.contains('/') || name == "." || name == "..") continue
            val childRel = if (rel.isEmpty()) name else "$rel/$name"
            if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                if (ProjectImporter.isSkippedDir(childRel)) continue
                File(dest, name).mkdirs()
                copyTree(tree, id, File(dest, name), childRel, cancel, total)
            } else {
                val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                context.contentResolver.openInputStream(uri)?.use { input ->
                    File(dest, name).outputStream().use { out ->
                        val buf = ByteArray(IO_BUFFER)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            total[0] += n
                            if (total[0] > MAX_IMPORT_BYTES) throw IOException("Project is larger than ${MAX_IMPORT_BYTES shr 30} GB")
                            out.write(buf, 0, n)
                        }
                    }
                }
            }
        }
    }

    private fun displayName(uri: Uri): String? = queryName(uri)

    private fun queryName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    private companion object {
        const val MAX_IMPORT_BYTES = 4L shl 30
    }
}
