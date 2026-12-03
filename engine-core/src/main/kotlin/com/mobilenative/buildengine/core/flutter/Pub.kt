package com.mobilenative.buildengine.core.flutter

import com.mobilenative.buildengine.core.model.BuildException
import com.mobilenative.buildengine.core.util.Json
import com.mobilenative.buildengine.core.util.Yaml
import com.mobilenative.buildengine.core.util.yMap
import com.mobilenative.buildengine.core.util.yStr
import java.io.File

/** A Dart semantic version (`major.minor.patch[-pre][+build]`). */
data class SemVer(val major: Int, val minor: Int, val patch: Int, val pre: String?) : Comparable<SemVer> {
    override fun compareTo(other: SemVer): Int {
        if (major != other.major) return major.compareTo(other.major)
        if (minor != other.minor) return minor.compareTo(other.minor)
        if (patch != other.patch) return patch.compareTo(other.patch)
        if (pre == other.pre) return 0
        if (pre == null) return 1
        if (other.pre == null) return -1
        val a = pre.split('.')
        val b = other.pre.split('.')
        for (i in 0 until minOf(a.size, b.size)) {
            val x = a[i].toIntOrNull()
            val y = b[i].toIntOrNull()
            val c = when {
                x != null && y != null -> x.compareTo(y)
                x != null -> -1
                y != null -> 1
                else -> a[i].compareTo(b[i])
            }
            if (c != 0) return c
        }
        return a.size.compareTo(b.size)
    }

    override fun toString() = "$major.$minor.$patch" + (pre?.let { "-$it" } ?: "")

    companion object {
        private val re = Regex("""^(\d+)\.(\d+)\.(\d+)(?:-([0-9A-Za-z.-]+))?(?:\+[0-9A-Za-z.-]+)?$""")
        fun parse(s: String): SemVer? = re.matchEntire(s.trim())?.let {
            SemVer(it.groupValues[1].toInt(), it.groupValues[2].toInt(), it.groupValues[3].toInt(), it.groupValues[4].ifEmpty { null })
        }
    }
}

/** Dart version constraint: `any`, `1.2.3`, `^1.2.3`, `>=1.0.0 <2.0.0`, ... */
class VersionConstraint(private val text: String) {
    private val checks: List<(SemVer) -> Boolean> = parse(text.trim())

    fun allows(v: SemVer): Boolean = checks.all { it(v) }

    /** Lower bound language version (`major.minor`) used for package_config.json. */
    fun lowerBoundLanguageVersion(): String? {
        val m = Regex("""(?:\^|>=|>)?\s*(\d+)\.(\d+)""").find(text) ?: return null
        return "${m.groupValues[1]}.${m.groupValues[2]}"
    }

    override fun toString() = text

    private fun parse(t: String): List<(SemVer) -> Boolean> {
        if (t.isEmpty() || t == "any") return emptyList()
        if (t.startsWith("^")) {
            val v = SemVer.parse(t.substring(1)) ?: throw IllegalArgumentException("Bad constraint $t")
            val upper = when {
                v.major > 0 -> SemVer(v.major + 1, 0, 0, null)
                v.minor > 0 -> SemVer(0, v.minor + 1, 0, null)
                else -> SemVer(0, 0, v.patch + 1, null)
            }
            return listOf({ x: SemVer -> x >= v }, { x: SemVer -> x < upper && !(x.pre != null && x.major == upper.major && x.minor == upper.minor && x.patch == upper.patch) })
        }
        val parts = Regex("""(>=|<=|>|<)?\s*([0-9][0-9A-Za-z.+-]*)""").findAll(t).toList()
        if (parts.isEmpty()) throw IllegalArgumentException("Bad constraint $t")
        return parts.map { m ->
            val op = m.groupValues[1]
            val v = SemVer.parse(m.groupValues[2]) ?: throw IllegalArgumentException("Bad version in $t")
            when (op) {
                ">=" -> { x: SemVer -> x >= v }
                ">" -> { x: SemVer -> x > v }
                "<=" -> { x: SemVer -> x <= v }
                "<" -> { x: SemVer -> x < v && !(v.pre == null && x.pre != null && x.major == v.major && x.minor == v.minor && x.patch == v.patch) }
                else -> { x: SemVer -> x.compareTo(v) == 0 }
            }
        }
    }
}

/** One resolved Dart package. */
data class DartPackage(val name: String, val root: File, val languageVersion: String?, val pubspec: Map<String, Any?>) {
    val packageUriRoot: File get() = File(root, "lib")
}

/**
 * Resolves the packages of a Flutter project fully offline against the bundled pub cache
 * and the embedded Flutter SDK, then writes `.dart_tool/package_config.json`.
 *
 * With a `pubspec.lock` the exact locked versions are used (the normal case — the lock file
 * is part of a Flutter project). Without one, a conservative resolver picks the newest
 * cached version satisfying every constraint and fails clearly on conflicts.
 */
class PubResolver(
    private val flutterSdk: File,
    private val pubCaches: List<File>,
    private val info: (String) -> Unit,
    private val warn: (String) -> Unit,
) {
    private val sdkPackages = mapOf(
        "flutter" to "packages/flutter",
        "flutter_test" to "packages/flutter_test",
        "flutter_localizations" to "packages/flutter_localizations",
        "flutter_web_plugins" to "packages/flutter_web_plugins",
        "flutter_driver" to "packages/flutter_driver",
        "integration_test" to "packages/integration_test",
        "sky_engine" to "bin/cache/pkg/sky_engine",
    )

    fun resolve(projectDir: File): List<DartPackage> {
        val pubspecFile = File(projectDir, "pubspec.yaml")
        val pubspec = readPubspec(pubspecFile)
        val rootName = pubspec.yStr("name") ?: throw BuildException("pub", "pubspec.yaml has no 'name'")
        val root = DartPackage(rootName, projectDir, languageVersion(pubspec), pubspec)
        val lock = File(projectDir, "pubspec.lock")
        val deps = if (lock.isFile) fromLock(projectDir, lock) else {
            warn("pubspec.lock not found — resolving dependencies from the offline pub cache (newest compatible versions).")
            solve(projectDir, pubspec)
        }
        val all = listOf(root) + deps.filter { it.name != rootName }
        // sky_engine is always required by package:flutter
        val withSky = if (all.none { it.name == "sky_engine" } && all.any { it.name == "flutter" }) all + sdkPackage("sky_engine") else all
        info("Dart packages: ${withSky.size} (${withSky.joinToString(limit = 12) { it.name }})")
        return withSky
    }

    fun writePackageConfig(packages: List<DartPackage>, file: File) {
        file.parentFile.mkdirs()
        val list = packages.map { p ->
            linkedMapOf<String, Any?>(
                "name" to p.name,
                "rootUri" to p.root.canonicalFile.toURI().toString().trimEnd('/') + "/",
                "packageUri" to "lib/",
            ).apply { p.languageVersion?.let { put("languageVersion", it) } }
        }
        file.writeText(Json.write(linkedMapOf("configVersion" to 2, "packages" to list, "generator" to "mnbe"), indent = 2))
    }

    private fun readPubspec(f: File): Map<String, Any?> {
        if (!f.isFile) throw BuildException("pub", "Missing ${f.path}")
        return try {
            Yaml.parseMap(f.readText())
        } catch (e: Exception) {
            throw BuildException("pub", "Cannot parse ${f.path}: ${e.message}", cause = e)
        }
    }

    private fun languageVersion(pubspec: Map<String, Any?>): String? =
        pubspec.yMap("environment")?.yStr("sdk")?.let { runCatching { VersionConstraint(it).lowerBoundLanguageVersion() }.getOrNull() }

    private fun packageAt(name: String, dir: File): DartPackage {
        val ps = File(dir, "pubspec.yaml").takeIf { it.isFile }?.let { readPubspec(it) } ?: emptyMap()
        return DartPackage(name, dir, languageVersion(ps), ps)
    }

    private fun sdkPackage(name: String): DartPackage {
        val rel = sdkPackages[name] ?: throw BuildException("pub", "Unknown SDK package '$name' (only Flutter SDK packages are supported)")
        val dir = File(flutterSdk, rel)
        if (!dir.isDirectory) throw BuildException("pub", "The embedded Flutter SDK does not contain $rel (needed for '$name')")
        return packageAt(name, dir)
    }

    private fun hostedDirs(name: String, version: String, url: String?): List<File> {
        val host = url?.removePrefix("https://")?.removePrefix("http://")?.trimEnd('/')?.replace(":", "%3A")?.replace("/", "%2F")
        return pubCaches.flatMap { cache ->
            buildList {
                if (host != null) add(File(cache, "hosted/$host/$name-$version"))
                add(File(cache, "hosted/pub.dev/$name-$version"))
                add(File(cache, "hosted/pub.dartlang.org/$name-$version"))
                File(cache, "hosted").listFiles()?.sortedBy { it.name }?.forEach { add(File(it, "$name-$version")) }
            }
        }
    }

    private fun fromLock(projectDir: File, lock: File): List<DartPackage> {
        val y = try { Yaml.parseMap(lock.readText()) } catch (e: Exception) {
            throw BuildException("pub", "Cannot parse pubspec.lock: ${e.message}", cause = e)
        }
        val packages = y.yMap("packages") ?: emptyMap()
        val out = ArrayList<DartPackage>()
        val missing = ArrayList<String>()
        for ((name, v) in packages) {
            val source = v.yStr("source")
            val version = v.yStr("version") ?: ""
            val desc = (v as? Map<*, *>)?.get("description")
            when (source) {
                "hosted" -> {
                    val dir = hostedDirs(name, version, desc.yStr("url")).firstOrNull { File(it, "pubspec.yaml").isFile }
                    if (dir == null) missing += "$name $version" else out += packageAt(name, dir)
                }
                "sdk" -> out += sdkPackage(name)
                "path" -> {
                    val p = desc.yStr("path") ?: (desc as? String) ?: ""
                    val dir = File(p).let { if (it.isAbsolute) it else File(projectDir, p) }.canonicalFile
                    if (!dir.isDirectory) missing += "$name (path: $p)" else out += packageAt(name, dir)
                }
                "git" -> {
                    val ref = desc.yStr("resolved-ref") ?: ""
                    val sub = desc.yStr("path")?.takeIf { it != "." } ?: ""
                    val dir = pubCaches.flatMap { c -> File(c, "git").listFiles()?.filter { it.isDirectory && it.name.endsWith(ref) }.orEmpty() }
                        .map { if (sub.isEmpty()) it else File(it, sub) }.firstOrNull { File(it, "pubspec.yaml").isFile }
                    if (dir == null) missing += "$name (git ${desc.yStr("url")} @ ${ref.take(10)})" else out += packageAt(name, dir)
                }
                else -> missing += "$name (unsupported source '$source')"
            }
        }
        if (missing.isNotEmpty()) {
            throw BuildException("pub", "These Dart packages are not available offline in the embedded pub cache:\n  " +
                missing.joinToString("\n  ") + "\nOnly packages bundled with the app's toolchain (or path dependencies inside the project) can be used.")
        }
        return out
    }

    /** Greedy offline resolution (used only when the project has no pubspec.lock). */
    private fun solve(projectDir: File, rootPubspec: Map<String, Any?>): List<DartPackage> {
        val chosen = LinkedHashMap<String, Pair<DartPackage, SemVer?>>()
        val constraints = HashMap<String, MutableList<Pair<String, VersionConstraint>>>()
        val queue = ArrayDeque<Triple<String, Any?, String>>() // name, spec, requester
        fun enqueueDeps(ps: Map<String, Any?>, requester: String, base: File) {
            ps.yMap("dependencies")?.forEach { (n, spec) ->
                val s = if (spec is Map<*, *> && spec["path"] is String) mapOf("path" to File(base, spec["path"] as String).path) else spec
                queue.add(Triple(n, s, requester))
            }
        }
        enqueueDeps(rootPubspec, rootPubspec.yStr("name") ?: "root", projectDir)
        while (queue.isNotEmpty()) {
            val (name, spec, requester) = queue.removeFirst()
            val existing = chosen[name]
            when {
                spec is Map<*, *> && spec["sdk"] != null -> if (existing == null) {
                    val p = sdkPackage(name); chosen[name] = p to null; enqueueDeps(p.pubspec, name, p.root)
                }
                spec is Map<*, *> && spec["path"] is String -> if (existing == null) {
                    val p = packageAt(name, File(spec["path"] as String).canonicalFile); chosen[name] = p to null; enqueueDeps(p.pubspec, name, p.root)
                }
                spec is Map<*, *> && spec["git"] != null ->
                    throw BuildException("pub", "Git dependency '$name' requires a pubspec.lock to be resolved offline")
                else -> {
                    val c = VersionConstraint((spec as? String) ?: (spec as? Map<*, *>)?.get("version") as? String ?: "any")
                    constraints.getOrPut(name) { ArrayList() } += requester to c
                    if (existing != null) {
                        val v = existing.second
                        if (v != null && !c.allows(v)) {
                            throw BuildException("pub", "Version conflict for '$name': $v was selected but $requester requires $c. " +
                                "Add a pubspec.lock to the project.")
                        }
                        continue
                    }
                    val all = constraints[name]!!.map { it.second }
                    val candidates = pubCaches.flatMap { cache ->
                        File(cache, "hosted").listFiles().orEmpty().flatMap { host ->
                            host.listFiles { f -> f.isDirectory && f.name.startsWith("$name-") }.orEmpty().toList()
                        }
                    }.mapNotNull { d -> SemVer.parse(d.name.removePrefix("$name-"))?.let { it to d } }
                        .filter { (v, _) -> v.pre == null && all.all { it.allows(v) } }
                        .maxByOrNull { it.first }
                        ?: throw BuildException("pub", "No version of '$name' satisfying ${all.joinToString(", ")} is available in the offline pub cache")
                    val p = packageAt(name, candidates.second)
                    chosen[name] = p to candidates.first
                    enqueueDeps(p.pubspec, "$name ${candidates.first}", p.root)
                }
            }
        }
        return chosen.values.map { it.first }
    }
}
