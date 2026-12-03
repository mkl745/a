package com.mobilenative.buildengine.core.maven

import com.mobilenative.buildengine.core.model.BuildException
import com.mobilenative.buildengine.core.util.Json
import com.mobilenative.buildengine.core.util.Xml
import com.mobilenative.buildengine.core.util.arr
import com.mobilenative.buildengine.core.util.obj
import com.mobilenative.buildengine.core.util.str
import org.w3c.dom.Element
import java.io.File

data class ModuleId(val group: String, val name: String) {
    override fun toString() = "$group:$name"
}

data class Requested(
    val id: ModuleId,
    /** null = must come from a platform/BOM constraint. */
    val version: String?,
    val strict: Boolean = false,
    val classifier: String? = null,
    val extension: String? = null,
    val excludes: Set<Pair<String?, String?>> = emptySet(),
    val transitive: Boolean = true,
    val runtime: Boolean = true,
    val compile: Boolean = true,
)

enum class ArtifactType { AAR, JAR, NONE }

data class ResolvedLibrary(
    val id: ModuleId,
    val version: String,
    val file: File?,
    val type: ArtifactType,
    val onCompileClasspath: Boolean,
    val onRuntimeClasspath: Boolean,
    /** Who pulled it in (for error messages). */
    val requestedBy: String,
) {
    val coordinate get() = "$id:$version"
}

/**
 * Resolves Maven / Gradle-module-metadata dependency graphs exclusively from local,
 * bundled repositories (no network). Conflict resolution follows Gradle's default:
 * the highest requested version wins, strict versions and BOM constraints are honored,
 * Kotlin Multiplatform / AndroidX "available-at" redirections are followed.
 */
class OfflineMavenResolver(private val repositories: List<File>) {
    private class ModuleData(
        val deps: List<Requested>,
        val constraints: List<Requested>,
        val file: File?,
        val type: ArtifactType,
        val redirect: Requested? = null,
        val dependencyManagement: Map<ModuleId, String> = emptyMap(),
    )

    private val moduleCache = HashMap<String, ModuleData?>()
    private val pomCache = HashMap<String, PomModel?>()
    val warnings = ArrayList<String>()

    fun versionDir(repo: File, id: ModuleId, version: String) = File(repo, id.group.replace('.', '/') + "/" + id.name + "/" + version)

    fun availableVersions(id: ModuleId): List<String> = listOf("", "-android", "-jvm").asSequence().map { suffix ->
        repositories.flatMap { repo ->
            File(repo, id.group.replace('.', '/') + "/" + id.name + suffix).listFiles()?.filter { it.isDirectory }?.map { it.name }.orEmpty()
        }
    }.firstOrNull { it.isNotEmpty() }.orEmpty().distinct().sortedWith(Versions.comparator)

    private fun findVersionDir(id: ModuleId, version: String): File? =
        repositories.map { versionDir(it, id, version) }.firstOrNull { it.isDirectory }

    /** Reads a BOM / platform: returns its managed versions. */
    fun readPlatform(id: ModuleId, version: String?): Map<ModuleId, String> {
        val v = version ?: availableVersions(id).lastOrNull() ?: throw missing(id, null, "platform")
        val result = LinkedHashMap<ModuleId, String>()
        loadPom(id, v)?.let { result.putAll(it.dependencyManagement) }
        loadModule(id, v)?.constraints?.forEach { c -> c.version?.let { result[c.id] = it } }
        if (findVersionDir(id, v) == null) throw missing(id, v, "platform")
        return result
    }

    /**
     * @param roots direct dependencies.
     * @param managed versions from platforms (BOMs) – used when a dependency has no version and as constraints.
     */
    fun resolve(roots: List<Requested>, managed: Map<ModuleId, String>): List<ResolvedLibrary> {
        val selected = HashMap<ModuleId, String>()
        val strict = HashMap<ModuleId, String>()
        roots.filter { it.strict && it.version != null }.forEach { strict[it.id] = it.version!! }
        var iteration = 0
        var result: Map<ModuleId, Node> = emptyMap()
        while (true) {
            iteration++
            val requests = HashMap<ModuleId, MutableList<String>>()
            val nodes = LinkedHashMap<ModuleId, Node>()
            val constraintRequests = HashMap<ModuleId, MutableList<String>>()
            // Breadth-first walk using currently selected versions.
            data class Item(val req: Requested, val from: String, val excludes: Set<Pair<String?, String?>>, val compile: Boolean, val runtime: Boolean)
            val queue = ArrayDeque<Item>()
            roots.forEach { queue += Item(it, "project", it.excludes, it.compile, it.runtime) }
            val visited = HashSet<Pair<ModuleId, Set<Pair<String?, String?>>>>()
            while (queue.isNotEmpty()) {
                val item = queue.removeFirst()
                val req = item.req
                val requestedVersion = req.version ?: managed[req.id]
                    ?: throw BuildException("dependencies", "No version specified for ${req.id} (requested by ${item.from}) and no BOM/platform manages it.")
                requests.getOrPut(req.id) { ArrayList() } += requestedVersion
                val version = (strict[req.id] ?: selected[req.id] ?: pickVersion(req.id, requestedVersion, item.from))
                    .let { if (strict.containsKey(req.id)) it else substituteIfMissing(req.id, it, item.from) }
                val existing = nodes[req.id]
                nodes[req.id] = Node(req.id, version, existing?.from ?: item.from, req.classifier ?: existing?.classifier, req.extension ?: existing?.extension,
                    (existing?.compile ?: false) || item.compile, (existing?.runtime ?: false) || item.runtime)
                if (!req.transitive) continue
                if (!visited.add(req.id to item.excludes)) continue
                val data = loadResolved(req.id, version) ?: throw missing(req.id, version, item.from)
                data.constraints.forEach { c -> c.version?.let { constraintRequests.getOrPut(c.id) { ArrayList() } += it } }
                for (d in data.deps) {
                    if (item.excludes.any { (g, m) -> (g == null || g == d.id.group) && (m == null || m == d.id.name) }) continue
                    // Gradle module metadata often declares versionless dependencies plus a constraint.
                    val dv = d.version ?: data.dependencyManagement[d.id] ?: data.constraints.firstOrNull { it.id == d.id }?.version
                        ?: managed[d.id] ?: constraintRequests[d.id]?.maxWithOrNull(Versions.comparator)
                        ?: availableVersions(d.id).lastOrNull()
                    queue += Item(d.copy(version = dv), "${req.id}:$version", item.excludes + d.excludes, item.compile && d.compile, item.runtime && d.runtime)
                }
            }
            // Select highest version per module (constraints apply only to modules in the graph).
            var changed = false
            for ((id, reqs) in requests) {
                if (strict.containsKey(id)) continue
                val candidates = reqs.map { pickVersion(id, it, nodes[id]?.from ?: "?") } +
                    constraintRequests[id].orEmpty().mapNotNull { runCatching { pickVersion(id, it, "constraint") }.getOrNull() } +
                    listOfNotNull(managed[id]?.let { m -> runCatching { pickVersion(id, m, "platform") }.getOrNull() })
                val best = substituteIfMissing(id, candidates.maxWithOrNull(Versions.comparator)!!, nodes[id]?.from ?: "?")
                if (selected[id] != best) { selected[id] = best; changed = true }
            }
            result = nodes
            if (!changed || iteration > 12) break
        }
        return result.values.map { n ->
            val data = loadResolved(n.id, n.version) ?: throw missing(n.id, n.version, n.from)
            val file = artifactFile(n, data)
            ResolvedLibrary(n.id, n.version, file, when {
                file == null -> ArtifactType.NONE
                file.name.endsWith(".aar") -> ArtifactType.AAR
                else -> ArtifactType.JAR
            }, n.compile, n.runtime, n.from)
        }.distinctBy { it.file?.canonicalPath ?: it.id.toString() } // KMP root + platform module may point at the same artifact
    }

    private data class Node(val id: ModuleId, val version: String, val from: String, val classifier: String?, val extension: String?,
                            val compile: Boolean, val runtime: Boolean)

    private fun artifactFile(n: Node, data: ModuleData): File? {
        // KMP root modules without a local directory redirect to their -android/-jvm variant.
        val dir = findVersionDir(n.id, n.version) ?: return data.file
        if (n.classifier != null || n.extension != null) {
            val f = File(dir, "${n.id.name}-${n.version}${n.classifier?.let { "-$it" } ?: ""}.${n.extension ?: "jar"}")
            if (f.isFile) return f
        }
        return data.file
    }

    private val substitutionsLogged = HashSet<String>()

    /**
     * Offline repositories only carry selected versions. When [version] is not bundled but a
     * newer one is, use the closest newer version - what Gradle's conflict resolution does as
     * soon as any other path requests it. Never downgrades.
     */
    private fun substituteIfMissing(id: ModuleId, version: String, from: String): String {
        if (findVersionDir(id, version) != null || kmpPlatformFallback(id, version) != null) return version
        val newer = availableVersions(id).firstOrNull { Versions.comparator.compare(it, version) > 0 } ?: return version
        if (substitutionsLogged.add("$id:$version")) {
            warnings += "$id:$version (required by $from) is not bundled offline; using $newer"
        }
        return newer
    }

    private fun pickVersion(id: ModuleId, spec: String, from: String): String {
        if (!Versions.isDynamic(spec)) return spec
        val available = availableVersions(id)
        return available.lastOrNull { Versions.matches(spec, it) }
            ?: throw BuildException("dependencies", "No offline version of $id matches '$spec' (requested by $from). Available: ${available.joinToString().ifEmpty { "none" }}")
    }

    private fun missing(id: ModuleId, version: String?, from: String): BuildException {
        val available = availableVersions(id)
        return BuildException("dependencies",
            "Library $id${version?.let { ":$it" } ?: ""} (required by $from) is not available offline. " +
                if (available.isNotEmpty()) "Bundled versions: ${available.joinToString()}. Change the project to use one of them."
                else "It is not part of the embedded offline repository; add its AAR/JAR to the module's libs/ folder or remove the dependency.")
    }

    /**
     * Repositories that only contain the Android/JVM variant of a Kotlin Multiplatform library
     * (e.g. `androidx.compose.runtime:runtime-android` without the root `runtime` metadata
     * module) are handled like Gradle's "available-at" redirect.
     */
    private fun kmpPlatformFallback(id: ModuleId, version: String): ModuleData? {
        for (suffix in listOf("-android", "-jvm")) {
            val target = ModuleId(id.group, id.name + suffix)
            if (findVersionDir(target, version) != null) {
                if (substitutionsLogged.add("kmp:$id:$version")) warnings += "$id:$version resolved to platform variant ${target.name}"
                return ModuleData(emptyList(), emptyList(), null, ArtifactType.NONE, Requested(target, version))
            }
        }
        return null
    }

    /** Follows "available-at" redirects (KMP / AndroidX multiplatform publications). */
    private fun loadResolved(id: ModuleId, version: String, depth: Int = 0): ModuleData? {
        val data = loadModule(id, version) ?: return null
        val r = data.redirect ?: return data
        if (depth > 4) return data
        val target = loadResolved(r.id, r.version ?: version, depth + 1) ?: return data
        // Keep the redirect target's deps & file, but remember constraints from both.
        return ModuleData(target.deps, data.constraints + target.constraints, target.file, target.type, null, target.dependencyManagement)
    }

    private fun loadModule(id: ModuleId, version: String): ModuleData? = moduleCache.getOrPut("$id:$version") {
        val dir = findVersionDir(id, version) ?: return@getOrPut kmpPlatformFallback(id, version)
        val gmm = File(dir, "${id.name}-$version.module")
        if (gmm.isFile) runCatching { parseGradleModule(gmm, id, version, dir) }.onFailure {
            warnings += "Could not read ${gmm.name}: ${it.message}; falling back to POM"
        }.getOrNull()?.let { return@getOrPut it }
        val pom = loadPom(id, version)
        val aar = File(dir, "${id.name}-$version.aar")
        val jar = File(dir, "${id.name}-$version.jar")
        val file = when {
            pom?.packaging == "aar" && aar.isFile -> aar
            aar.isFile -> aar
            jar.isFile -> jar
            else -> null
        }
        ModuleData(pom?.dependencies.orEmpty(), emptyList(), file, if (file == null) ArtifactType.NONE else if (file == aar) ArtifactType.AAR else ArtifactType.JAR,
            dependencyManagement = pom?.dependencyManagement.orEmpty())
    }

    @Suppress("UNCHECKED_CAST")
    private fun parseGradleModule(file: File, id: ModuleId, version: String, dir: File): ModuleData {
        val root = Json.parseObject(file.readText())
        val variants = root.arr("variants").orEmpty().map { it as Map<String, Any?> }
        fun attrs(v: Map<String, Any?>) = v.obj("attributes").orEmpty()
        fun score(v: Map<String, Any?>): Int {
            val a = attrs(v)
            if (a["org.gradle.category"] != null && a["org.gradle.category"] != "library") return -1
            if (a["org.gradle.docstype"] != null) return -1
            val usage = a["org.gradle.usage"] as? String ?: ""
            var s = 0
            when {
                usage == "java-runtime" || usage == "kotlin-runtime" -> s += 20
                usage == "java-api" || usage == "kotlin-api" -> s += 10
                usage.isNotEmpty() -> return -1
            }
            when (a["org.jetbrains.kotlin.platform.type"]) {
                "androidJvm" -> s += 8
                "jvm" -> s += 6
                null -> s += 4
                else -> return -1 // js, native, wasm...
            }
            val bt = a["com.android.build.api.attributes.BuildTypeAttr"]
            if (bt == "release") s += 2 else if (bt != null) s -= 1
            if (a["org.gradle.jvm.environment"] == "android") s += 3
            else if (a["org.gradle.jvm.environment"] == "standard-jvm") s += 1
            if (a["org.gradle.libraryelements"] == "aar" || a["org.gradle.libraryelements"] == "jar") s += 1
            return s
        }
        val best = variants.maxByOrNull { score(it) }?.takeIf { score(it) >= 0 }
            ?: return ModuleData(emptyList(), emptyList(), null, ArtifactType.NONE)
        best.obj("available-at")?.let { at ->
            return ModuleData(emptyList(), emptyList(), null, ArtifactType.NONE,
                redirect = Requested(ModuleId(at.str("group")!!, at.str("module")!!), at.str("version")))
        }
        fun reqs(key: String) = best.arr(key).orEmpty().map { it as Map<String, Any?> }.map { d ->
            val v = d.obj("version")
            val strictly = v?.str("strictly")
            Requested(
                ModuleId(d.str("group")!!, d.str("module")!!),
                strictly ?: v?.str("requires") ?: v?.str("prefers"),
                strict = strictly != null,
                excludes = d.arr("excludes").orEmpty().map { e -> (e as Map<String, Any?>).let { x -> x.str("group")?.takeIf { it != "*" } to x.str("module")?.takeIf { it != "*" } } }.toSet(),
            )
        }
        val files = best.arr("files").orEmpty().map { it as Map<String, Any?> }
        val f = files.firstNotNullOfOrNull { fm -> File(dir, fm.str("url") ?: fm.str("name") ?: return@firstNotNullOfOrNull null).takeIf { it.isFile } }
            ?: listOf("aar", "jar").map { File(dir, "${id.name}-$version.$it") }.firstOrNull { it.isFile }
        // BOM-like "platform" modules publish constraints only.
        val platformConstraints = variants.filter { attrs(it)["org.gradle.category"] == "platform" }
            .flatMap { v -> v.arr("dependencyConstraints").orEmpty().map { it as Map<String, Any?> } }
            .map { d -> Requested(ModuleId(d.str("group")!!, d.str("module")!!), d.obj("version")?.let { it.str("strictly") ?: it.str("requires") }) }
        return ModuleData(reqs("dependencies"), reqs("dependencyConstraints") + platformConstraints, f,
            when { f == null -> ArtifactType.NONE; f.name.endsWith(".aar") -> ArtifactType.AAR; else -> ArtifactType.JAR })
    }

    // ---------------- POM handling ----------------
    private class PomModel(
        val groupId: String, val artifactId: String, val version: String, val packaging: String,
        val properties: Map<String, String>,
        val dependencies: List<Requested>,
        val dependencyManagement: Map<ModuleId, String>,
    )

    private fun loadPom(id: ModuleId, version: String, depth: Int = 0): PomModel? = pomCache.getOrPut("$id:$version") {
        val dir = findVersionDir(id, version) ?: return@getOrPut null
        val f = File(dir, "${id.name}-$version.pom")
        if (!f.isFile) return@getOrPut null
        runCatching { parsePom(f, depth) }.onFailure { warnings += "Could not parse ${f.name}: ${it.message}" }.getOrNull()
    }

    private fun parsePom(f: File, depth: Int): PomModel {
        val doc = Xml.parse(f)
        val project = doc.documentElement
        val parentEl = Xml.child(project, "parent")
        val parent = if (parentEl != null && depth < 10) {
            val pg = Xml.childText(parentEl, "groupId")!!
            val pa = Xml.childText(parentEl, "artifactId")!!
            val pv = Xml.childText(parentEl, "version")!!
            loadPom(ModuleId(pg, pa), pv, depth + 1)
        } else null
        val groupId = Xml.childText(project, "groupId") ?: parentEl?.let { Xml.childText(it, "groupId") } ?: ""
        val artifactId = Xml.childText(project, "artifactId") ?: ""
        val version = Xml.childText(project, "version") ?: parentEl?.let { Xml.childText(it, "version") } ?: ""
        val props = HashMap<String, String>()
        parent?.properties?.let { props.putAll(it) }
        Xml.child(project, "properties")?.let { p -> Xml.children(p).forEach { props[it.tagName] = it.textContent.trim() } }
        props["project.groupId"] = groupId; props["pom.groupId"] = groupId; props["groupId"] = groupId
        props["project.version"] = version; props["pom.version"] = version; props["version"] = version
        props["project.artifactId"] = artifactId
        parent?.let { props["project.parent.version"] = it.version; props["parent.version"] = it.version; props["project.parent.groupId"] = it.groupId }
        fun interp(s: String?): String? {
            var r = s ?: return null
            repeat(5) { r = Regex("""\$\{([^}]+)\}""").replace(r) { m -> props[m.groupValues[1]] ?: m.value } }
            return r
        }
        val dm = LinkedHashMap<ModuleId, String>()
        parent?.dependencyManagement?.let { dm.putAll(it) }
        Xml.child(project, "dependencyManagement")?.let { Xml.child(it, "dependencies") }?.let { deps ->
            for (d in Xml.children(deps, "dependency")) {
                val g = interp(Xml.childText(d, "groupId")) ?: continue
                val a = interp(Xml.childText(d, "artifactId")) ?: continue
                val v = interp(Xml.childText(d, "version")) ?: continue
                if (Xml.childText(d, "scope") == "import" && Xml.childText(d, "type") == "pom") {
                    loadPom(ModuleId(g, a), v, depth + 1)?.dependencyManagement?.let { dm.putAll(it) }
                } else dm[ModuleId(g, a)] = v
            }
        }
        val deps = ArrayList<Requested>()
        Xml.child(project, "dependencies")?.let { ds ->
            for (d in Xml.children(ds, "dependency")) {
                val scope = Xml.childText(d, "scope") ?: "compile"
                if (scope == "test" || scope == "provided" || scope == "system" || scope == "import") continue
                if (Xml.childText(d, "optional") == "true") continue
                val g = interp(Xml.childText(d, "groupId")) ?: continue
                val a = interp(Xml.childText(d, "artifactId")) ?: continue
                val mid = ModuleId(g, a)
                val v = interp(Xml.childText(d, "version")) ?: dm[mid]
                val excl = Xml.child(d, "exclusions")?.let { ex -> Xml.children(ex, "exclusion").map { e: Element ->
                    Xml.childText(e, "groupId")?.takeIf { it != "*" } to Xml.childText(e, "artifactId")?.takeIf { it != "*" }
                } }.orEmpty().toSet()
                deps += Requested(mid, v, classifier = Xml.childText(d, "classifier"), excludes = excl, compile = scope != "runtime")
            }
        }
        return PomModel(groupId, artifactId, version, Xml.childText(project, "packaging") ?: "jar", props, deps, dm)
    }
}
