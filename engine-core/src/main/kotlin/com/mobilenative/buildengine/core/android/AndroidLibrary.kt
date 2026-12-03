package com.mobilenative.buildengine.core.android

import com.mobilenative.buildengine.core.util.Hashing
import com.mobilenative.buildengine.core.util.IO_BUFFER
import com.mobilenative.buildengine.core.util.Xml
import com.mobilenative.buildengine.core.util.deleteRecursivelySafe
import com.mobilenative.buildengine.core.util.isInside
import java.io.File
import java.util.zip.ZipFile

/** A dependency contributing classes and possibly Android resources/manifest/assets/native libs. */
data class AndroidLibrary(
    val name: String,
    val packageName: String?,
    val manifest: File?,
    val classJars: List<File>,
    val resDir: File?,
    val assetsDir: File?,
    val jniDir: File?,
    val proguardRules: File?,
    val onCompileClasspath: Boolean = true,
    val onRuntimeClasspath: Boolean = true,
    val minSdk: Int? = null,
) {
    val hasResources: Boolean get() = resDir?.listFiles()?.isNotEmpty() == true
}

/** Extracts AAR files into a shared, content-keyed cache (each AAR is unpacked once). */
class AarExtractor(private val cacheRoot: File) {
    fun extract(aar: File, name: String, compile: Boolean = true, runtime: Boolean = true): AndroidLibrary {
        val key = Hashing.sha256("${aar.canonicalPath}|${aar.length()}|${aar.lastModified()}").take(24)
        val dir = File(cacheRoot, "aar/$key")
        val done = File(dir, ".complete")
        if (!done.isFile) {
            deleteRecursivelySafe(dir)
            dir.mkdirs()
            ZipFile(aar).use { zip ->
                val buf = ByteArray(IO_BUFFER)
                for (e in zip.entries()) {
                    if (e.isDirectory) continue
                    val out = File(dir, e.name)
                    if (!isInside(dir, out)) continue
                    out.parentFile.mkdirs()
                    zip.getInputStream(e).use { i -> out.outputStream().use { o -> while (true) { val n = i.read(buf); if (n < 0) break; o.write(buf, 0, n) } } }
                }
            }
            done.writeText(aar.path)
        }
        return fromExploded(dir, name, compile, runtime)
    }

    companion object {
        fun fromExploded(dir: File, name: String, compile: Boolean = true, runtime: Boolean = true): AndroidLibrary {
            val manifest = File(dir, "AndroidManifest.xml").takeIf { it.isFile }
            val pkg = manifest?.let { readPackage(it) }
            val jars = buildList {
                File(dir, "classes.jar").takeIf { it.isFile }?.let { add(it) }
                File(dir, "libs").listFiles { f -> f.name.endsWith(".jar") }?.sortedBy { it.name }?.let { addAll(it) }
            }
            return AndroidLibrary(
                name = name,
                packageName = pkg,
                manifest = manifest,
                classJars = jars,
                resDir = File(dir, "res").takeIf { it.isDirectory },
                assetsDir = File(dir, "assets").takeIf { it.isDirectory },
                jniDir = File(dir, "jni").takeIf { it.isDirectory },
                proguardRules = File(dir, "proguard.txt").takeIf { it.isFile },
                onCompileClasspath = compile,
                onRuntimeClasspath = runtime,
                minSdk = manifest?.let { readMinSdk(it) },
            )
        }

        fun readPackage(manifest: File): String? = runCatching {
            Xml.parse(manifest).documentElement.getAttribute("package").ifBlank { null }
        }.getOrNull()

        fun readMinSdk(manifest: File): Int? = runCatching {
            val doc = Xml.parse(manifest, namespaceAware = true)
            val usesSdk = doc.getElementsByTagName("uses-sdk").item(0) as? org.w3c.dom.Element ?: return null
            usesSdk.getAttributeNS(ManifestMerger.ANDROID_NS, "minSdkVersion").toIntOrNull()
        }.getOrNull()
    }
}
