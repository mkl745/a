package com.mobilenative.buildengine.core.gradle

import java.io.File
import java.util.Properties

/**
 * Reads an Android Gradle project (settings + module build scripts, Groovy or Kotlin DSL,
 * plus gradle/libs.versions.toml and gradle.properties) into a [GradleProject].
 *
 * @param externalValues extra symbols, e.g. `flutter.minSdkVersion` for Flutter templates.
 */
class GradleProjectParser(
    private val rootDir: File,
    private val externalValues: Map<String, String> = emptyMap(),
) {
    private val warnings = ArrayList<String>()
    private val gradleProps = Properties().apply {
        listOf(File(rootDir, "gradle.properties"), File(rootDir, "local.properties")).filter { it.isFile }
            .forEach { f -> f.inputStream().use { load(it) } }
    }
    private val catalog: VersionCatalog = File(rootDir, "gradle/libs.versions.toml").takeIf { it.isFile }
        ?.let { runCatching { VersionCatalog.parse(it.readText()) }.onFailure { e -> warnings += "Could not parse version catalog: ${e.message}" }.getOrNull() }
        ?: VersionCatalog.EMPTY
    private val rootScript: ScriptText? = listOf("build.gradle.kts", "build.gradle").map { File(rootDir, it) }.firstOrNull { it.isFile }?.let { ScriptText(it.readText()) }
    private val rootSymbols: Map<String, String> = rootScript?.let { collectSymbols(it, emptyMap()) }.orEmpty()

    fun parse(): GradleProject {
        val includes = readIncludes()
        val modules = LinkedHashMap<String, ModuleConfig>()
        for ((path, dir) in includes) {
            if (dir.isDirectory) modules[path] = parseModule(path, dir)
        }
        if (modules.values.none { it.kind == ModuleKind.APPLICATION }) {
            // Single-module project whose root is the app module.
            val rootBuild = listOf("build.gradle.kts", "build.gradle").map { File(rootDir, it) }.firstOrNull { it.isFile }
            if (rootBuild != null && rootBuild.readText().contains("com.android.application") || File(rootDir, "src/main/AndroidManifest.xml").isFile) {
                modules[":"] = parseModule(":", rootDir)
            }
        }
        return GradleProject(rootDir, modules, catalog, gradleProps)
    }

    private fun readIncludes(): List<Pair<String, File>> {
        val settings = listOf("settings.gradle.kts", "settings.gradle").map { File(rootDir, it) }.firstOrNull { it.isFile }
            ?: return listOf(":app" to File(rootDir, "app"))
        val script = ScriptText(settings.readText())
        val paths = LinkedHashSet<String>()
        Regex("""(?<![\w.])include\s*\(?([^)\n]*)\)?""").findAll(script.text).forEach { m ->
            ScriptText.splitArgs(m.groupValues[1]).mapNotNull { ScriptText.stringLiteral(it) }.forEach { paths += if (it.startsWith(":")) it else ":$it" }
        }
        val customDirs = HashMap<String, String>()
        Regex("""project\(\s*["'](:[^"']+)["']\s*\)\.projectDir\s*=\s*(?:new\s+File\(|file\()\s*(?:rootDir\s*,\s*|settingsDir\s*,\s*)?["']([^"']+)["']""")
            .findAll(script.text).forEach { customDirs[it.groupValues[1]] = it.groupValues[2] }
        return paths.map { p -> p to File(rootDir, customDirs[p] ?: p.trimStart(':').replace(':', '/')) }
    }

    private fun parseModule(path: String, dir: File): ModuleConfig {
        val localWarnings = ArrayList<String>()
        val buildFile = listOf("build.gradle.kts", "build.gradle").map { File(dir, it) }.firstOrNull { it.isFile }
        val script = ScriptText(buildFile?.readText() ?: "")
        val symbols = HashMap(rootSymbols).apply { putAll(collectSymbols(script, rootSymbols)) }
        val ev = Evaluator(symbols)
        val plugins = readPlugins(script)
        val kind = when {
            "com.android.application" in plugins -> ModuleKind.APPLICATION
            "com.android.library" in plugins -> ModuleKind.ANDROID_LIBRARY
            plugins.any { it == "java-library" || it == "java" || it == "org.jetbrains.kotlin.jvm" || it == "kotlin" } -> ModuleKind.JVM_LIBRARY
            buildFile == null && File(dir, "src/main/AndroidManifest.xml").isFile -> ModuleKind.APPLICATION
            else -> ModuleKind.UNKNOWN
        }
        val android = script.topLevelBlocks("android").joinToString("\n") { it.body }
        val defaultConfig = script.blocks("defaultConfig", android).joinToString("\n") { it.body }
        fun value(body: String, vararg keys: String): String? = keys.firstNotNullOfOrNull { k -> findValue(body, k)?.let { ev.eval(it) } }
        fun intValue(body: String, vararg keys: String): Int? = keys.firstNotNullOfOrNull { k ->
            findValue(body, k)?.let { raw ->
                val v = ev.eval(raw)
                v?.toIntOrNull() ?: run {
                    // compileSdk = release(36) / compileSdkPreview etc.
                    Regex("""(\d+)""").find(raw)?.takeIf { raw.trim().startsWith("release") || raw.trim().startsWith("android-") }?.groupValues?.get(1)?.toInt()
                        ?: run { if (v == null) localWarnings += "Could not evaluate '$k = $raw' in ${buildFile?.name}"; null }
                }
            }
        }

        val buildFeatures = script.blocks("buildFeatures", android).joinToString("\n") { it.body }
        fun feature(name: String): Boolean? = findValue(buildFeatures, name)?.let { ev.eval(it)?.toBooleanStrictOrNull() }
            ?: findValue(android, "buildFeatures.$name")?.let { ev.eval(it)?.toBooleanStrictOrNull() }

        val composePlugin = plugins.any { it == "org.jetbrains.kotlin.plugin.compose" }
        val compose = feature("compose") ?: composePlugin
        val compileOptions = script.blocks("compileOptions", android).joinToString("\n") { it.body }
        val kotlinOptionsBody = (script.blocks("kotlinOptions", android) + script.blocks("compilerOptions") + script.blocks("kotlinOptions"))
            .joinToString("\n") { it.body }
        val jvmTarget = findValue(kotlinOptionsBody, "jvmTarget")?.let { ev.eval(it) }
            ?: findValue(compileOptions, "targetCompatibility")?.let { ev.eval(it) }
            ?: Regex("""jvmToolchain\(\s*(\d+)\s*\)""").find(script.text)?.groupValues?.get(1)

        val buildTypes = LinkedHashMap<String, BuildTypeConfig>()
        script.blocks("buildTypes", android).forEach { bt ->
            for (name in listOf("debug", "release")) {
                val bodies = script.blocks(name, bt.body) + script.blocks("getByName(\"$name\")", bt.body) +
                    Regex("""getByName\(\s*["']$name["']\s*\)\s*\{""").findAll(bt.body).map { m ->
                        val close = ScriptText.matchBrace(bt.body, m.range.last)
                        ScriptText.Block(name, if (close > 0) bt.body.substring(m.range.last + 1, close) else "", m.range.last + 1)
                    }.toList()
                val body = bodies.joinToString("\n") { it.body }
                if (body.isBlank()) continue
                buildTypes[name] = BuildTypeConfig(
                    name = name,
                    minifyEnabled = value(body, "isMinifyEnabled", "minifyEnabled")?.toBooleanStrictOrNull(),
                    shrinkResources = value(body, "isShrinkResources", "shrinkResources")?.toBooleanStrictOrNull(),
                    debuggable = value(body, "isDebuggable", "debuggable")?.toBooleanStrictOrNull(),
                    applicationIdSuffix = value(body, "applicationIdSuffix"),
                    versionNameSuffix = value(body, "versionNameSuffix"),
                    proguardFiles = readProguardFiles(body, ev),
                    buildConfigFields = readTriples(body, "buildConfigField", ev).map { BuildConfigField(it.first, it.second, it.third) },
                    resValues = readTriples(body, "resValue", ev).map { ResValue(it.first, it.second, it.third) },
                    manifestPlaceholders = readPlaceholders(body, ev),
                    signingConfig = Regex("""signingConfig\s*=?\s*signingConfigs\.(?:getByName\(\s*["'])?(\w+)""").find(body)?.groupValues?.get(1),
                )
            }
        }

        val sourceSets = readSourceSets(script, android, ev)
        val deps = readDependencies(script, ev, localWarnings)
        val desugar = findValue(compileOptions, "isCoreLibraryDesugaringEnabled")?.let { ev.eval(it) }?.toBoolean()
            ?: findValue(compileOptions, "coreLibraryDesugaringEnabled")?.let { ev.eval(it) }?.toBoolean() ?: false

        warnings += localWarnings
        return ModuleConfig(
            path = path,
            dir = dir,
            buildFile = buildFile,
            kind = kind,
            plugins = plugins,
            namespace = value(android, "namespace"),
            applicationId = value(defaultConfig, "applicationId"),
            compileSdk = intValue(android, "compileSdk", "compileSdkVersion"),
            minSdk = intValue(defaultConfig, "minSdk", "minSdkVersion"),
            targetSdk = intValue(defaultConfig, "targetSdk", "targetSdkVersion"),
            versionCode = intValue(defaultConfig, "versionCode"),
            versionName = value(defaultConfig, "versionName"),
            compose = compose,
            buildConfig = feature("buildConfig") ?: (gradleProps.getProperty("android.defaults.buildfeatures.buildconfig")?.toBoolean() ?: false),
            viewBinding = feature("viewBinding") ?: false,
            dataBinding = feature("dataBinding") ?: false,
            jvmTarget = jvmTarget?.removePrefix("1.")?.let { if (it == "8") "1.8" else it },
            coreLibraryDesugaring = desugar,
            defaultBuildConfigFields = readTriples(defaultConfig, "buildConfigField", ev).map { BuildConfigField(it.first, it.second, it.third) },
            defaultResValues = readTriples(defaultConfig, "resValue", ev).map { ResValue(it.first, it.second, it.third) },
            defaultManifestPlaceholders = readPlaceholders(defaultConfig, ev),
            buildTypes = buildTypes,
            dependencies = deps,
            sourceSets = sourceSets,
            warnings = localWarnings,
            abiFilters = readAbiFilters(script, defaultConfig),
        )
    }

    /** Handles `abiFilters += listOf(..)`, `abiFilters.add(..)`, `abiFilters.addAll(..)` and Groovy `abiFilters 'a', 'b'`. */
    private fun readAbiFilters(script: ScriptText, defaultConfig: String): Set<String> {
        val known = setOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64", "riscv64")
        val out = LinkedHashSet<String>()
        for (ndk in script.blocks("ndk", defaultConfig)) {
            for (line in ndk.body.lines()) {
                if (!line.contains("abiFilters")) continue
                Regex("""["']([\w-]+)["']""").findAll(line.substringAfter("abiFilters")).forEach { m ->
                    val abi = m.groupValues[1]
                    if (abi in known) out += abi else warnings += "Unknown ABI '$abi' in ndk.abiFilters"
                }
            }
        }
        return out
    }

    private fun readPlugins(script: ScriptText): Set<String> {
        val ids = LinkedHashSet<String>()
        val pluginsBody = script.blocks("plugins").joinToString("\n") { it.body }
        Regex("""(?<![\w.])id\s*\(?\s*["']([^"']+)["']""").findAll(pluginsBody).forEach { ids += it.groupValues[1] }
        Regex("""alias\(\s*libs\.plugins\.([\w.]+)\s*\)""").findAll(pluginsBody).forEach { m ->
            catalog.plugin(m.groupValues[1])?.let { ids += it } ?: run {
                val a = m.groupValues[1]
                // Common aliases when the catalog is missing.
                when {
                    a.contains("android.application") -> ids += "com.android.application"
                    a.contains("android.library") -> ids += "com.android.library"
                    a.contains("compose") -> ids += "org.jetbrains.kotlin.plugin.compose"
                    a.contains("kotlin.android") -> ids += "org.jetbrains.kotlin.android"
                }
            }
        }
        Regex("""kotlin\(\s*["']([\w.\-]+)["']\s*\)""").findAll(pluginsBody).forEach { ids += "org.jetbrains.kotlin." + it.groupValues[1] }
        Regex("""`([\w\-]+)`""").findAll(pluginsBody).forEach { ids += it.groupValues[1] }
        Regex("""(?<![\w.])(java-library|application)(?![\w-])""").findAll(pluginsBody).forEach { if (!ScriptText.inString(pluginsBody, it.range.first)) ids += it.groupValues[1] }
        Regex("""apply\s+plugin\s*:\s*["']([^"']+)["']""").findAll(script.text).forEach { ids += it.groupValues[1] }
        Regex("""apply\(\s*plugin\s*=\s*["']([^"']+)["']\s*\)""").findAll(script.text).forEach { ids += it.groupValues[1] }
        // Legacy ids
        val mapped = ids.map {
            when (it) {
                "android", "com.android.application" -> "com.android.application"
                "android-library", "com.android.library" -> "com.android.library"
                "kotlin-android" -> "org.jetbrains.kotlin.android"
                "kotlin-parcelize" -> "org.jetbrains.kotlin.plugin.parcelize"
                "kotlin-kapt" -> "org.jetbrains.kotlin.kapt"
                else -> it
            }
        }
        return mapped.toSet()
    }

    /** Finds `key = expr`, `key expr` or `key(expr)` on its own statement within [body]; returns raw expr. */
    private fun findValue(body: String, key: String): String? {
        val re = Regex("""(?m)(?:^|[;{])\s*${Regex.escape(key)}(?:\s*=\s*|\s+|\s*\(\s*)(.+)$""")
        var result: String? = null
        for (m in re.findAll(body)) {
            if (ScriptText.inString(body, m.range.first)) continue
            var expr = m.groupValues[1].trim().removeSuffix(";")
            val startsParen = m.value.trimEnd().let { v -> Regex("""${Regex.escape(key)}\s*\(""").containsMatchIn(v) } &&
                !Regex("""${Regex.escape(key)}\s*=""").containsMatchIn(m.value)
            if (startsParen) {
                // key(expr) – take until matching paren
                var depth = 1
                val sb = StringBuilder()
                for (c in expr) {
                    if (c == '(') depth++
                    if (c == ')') { depth--; if (depth == 0) break }
                    sb.append(c)
                }
                expr = sb.toString().trim()
            }
            if (!startsParen) expr = cutStatement(expr)
            if (expr.endsWith("{")) continue // it's a block, not a value
            result = expr // last assignment wins
        }
        return result
    }

    /** Cuts an expression at the first top-level `;` or unbalanced `}` (several statements on one line). */
    private fun cutStatement(expr: String): String {
        var depth = 0
        var quote: Char? = null
        var i = 0
        while (i < expr.length) {
            val c = expr[i]
            when {
                quote != null -> { if (c == '\\') i++ else if (c == quote) quote = null }
                c == '"' || c == '\'' -> quote = c
                c == '(' || c == '[' || c == '{' -> depth++
                c == ')' || c == ']' -> depth--
                c == '}' -> { if (depth == 0) return expr.substring(0, i).trim(); depth-- }
                c == ';' && depth == 0 -> return expr.substring(0, i).trim()
            }
            i++
        }
        return expr.trim()
    }

    private fun readProguardFiles(body: String, ev: Evaluator): List<String> {
        val out = ArrayList<String>()
        Regex("""proguardFiles?\s*\(?([^\n]*)""").findAll(body).forEach { m ->
            val args = m.groupValues[1].trim().removeSuffix(")")
            for (a in ScriptText.splitArgs(args)) {
                when {
                    a.contains("getDefaultProguardFile") -> out += "@default:" + (Regex("""["']([^"']+)["']""").find(a)?.groupValues?.get(1) ?: "proguard-android-optimize.txt")
                    else -> (ScriptText.stringLiteral(a) ?: Regex("""file\(\s*["']([^"']+)["']\s*\)""").find(a)?.groupValues?.get(1) ?: ev.eval(a))?.let { out += it }
                }
            }
        }
        return out
    }

    private fun readTriples(body: String, fn: String, ev: Evaluator): List<Triple<String, String, String>> =
        Regex("""(?<![\w.])$fn\s*\(?([^\n]*)""").findAll(body).mapNotNull { m ->
            val args = ScriptText.splitArgs(m.groupValues[1].trim().removeSuffix(")"))
            if (args.size != 3) null else {
                val a = ev.eval(args[0]); val b = ev.eval(args[1]); val c = ScriptText.stringLiteral(args[2]) ?: ev.eval(args[2])
                if (a == null || b == null || c == null) null else Triple(a, b, c)
            }
        }.toList()

    private fun readPlaceholders(body: String, ev: Evaluator): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        Regex("""manifestPlaceholders\s*\[\s*["']([^"']+)["']\s*]\s*=\s*([^\n]+)""").findAll(body).forEach { m ->
            ev.eval(m.groupValues[2])?.let { out[m.groupValues[1]] = it }
        }
        Regex("""manifestPlaceholders(?:\s*\+?=\s*|\.putAll\()\s*(?:mapOf\(|\[)([^\n]*)""").findAll(body).forEach { m ->
            for (a in ScriptText.splitArgs(m.groupValues[1].trimEnd(')', ']'))) {
                val kv = a.split(Regex("""\s+to\s+|:"""), limit = 2)
                if (kv.size == 2) {
                    val k = ScriptText.stringLiteral(kv[0].trim()) ?: kv[0].trim()
                    ev.eval(kv[1].trim())?.let { out[k] = it }
                }
            }
        }
        Regex("""addManifestPlaceholders\(\s*(?:mapOf\(|\[)([^\n]*)""").findAll(body).forEach { m ->
            for (a in ScriptText.splitArgs(m.groupValues[1].trimEnd(')', ']'))) {
                val kv = a.split(Regex("""\s+to\s+|:"""), limit = 2)
                if (kv.size == 2) ev.eval(kv[1].trim())?.let { out[ScriptText.stringLiteral(kv[0].trim()) ?: kv[0].trim()] = it }
            }
        }
        return out
    }

    private fun readSourceSets(script: ScriptText, android: String, ev: Evaluator): Map<String, SourceSetDirs> {
        val result = HashMap<String, SourceSetDirs>()
        for (ss in script.blocks("sourceSets", android)) {
            for (name in listOf("main", "debug", "release")) {
                val body = (script.blocks(name, ss.body) + Regex("""getByName\(\s*["']$name["']\s*\)\s*\{""").findAll(ss.body).map { m ->
                    val close = ScriptText.matchBrace(ss.body, m.range.last)
                    ScriptText.Block(name, if (close > 0) ss.body.substring(m.range.last + 1, close) else "", 0)
                }).joinToString("\n") { it.body }
                if (body.isBlank()) continue
                fun dirs(kind: String): List<String> {
                    val out = ArrayList<String>()
                    Regex("""(?<![\w])$kind\.(?:srcDirs?|setSrcDirs)\s*(?:\+?=\s*|\()?\s*(?:listOf\(|\[|files\()?([^\n]*)""").findAll(body).forEach { m ->
                        ScriptText.splitArgs(m.groupValues[1].trimEnd(')', ']')).mapNotNull { ScriptText.stringLiteral(it) ?: ev.eval(it) }.forEach { out += it }
                    }
                    return out
                }
                val manifest = Regex("""manifest\.srcFile\s*\(?\s*["']([^"']+)["']""").find(body)?.groupValues?.get(1)
                result[name] = SourceSetDirs(dirs("java"), dirs("kotlin"), dirs("res"), dirs("assets"), dirs("jniLibs"), manifest)
            }
        }
        return result
    }

    private val configurations = listOf(
        "implementation", "api", "compileOnly", "runtimeOnly", "compile",
        "debugImplementation", "releaseImplementation", "debugApi", "releaseApi", "debugCompileOnly", "releaseCompileOnly",
        "debugRuntimeOnly", "releaseRuntimeOnly",
        "kapt", "ksp", "annotationProcessor", "coreLibraryDesugaring",
        "testImplementation", "androidTestImplementation", "testRuntimeOnly", "testAnnotationProcessor", "kaptTest", "kspTest",
        "lintChecks", "lintPublish", "wearApp", "baselineProfile",
    )

    private fun readDependencies(script: ScriptText, ev: Evaluator, warns: MutableList<String>): List<DeclaredDependency> {
        val out = ArrayList<DeclaredDependency>()
        val confRe = Regex("""(?m)(?:^|[;{])[ \t]*["']?(${configurations.joinToString("|")})["']?[ \t]*(\(|[ \t])""")
        for (block in script.topLevelBlocks("dependencies")) {
            val body = block.body
            var idx = 0
            while (true) {
                val m = confRe.find(body, idx) ?: break
                idx = m.range.last + 1
                if (ScriptText.inString(body, m.range.first)) continue
                val conf = m.groupValues[1]
                val argStart = m.range.last
                if (m.groupValues[2] == "(") {
                    val close = ScriptText.matchBrace(body, argStart, '(', ')')
                    if (close < 0) break
                    val expr = body.substring(argStart + 1, close)
                    idx = close + 1
                    // Optional trailing configuration closure: { exclude(...) }
                    var closure = ""
                    val rest = body.substring(close + 1)
                    val trimmed = rest.trimStart(' ', '\t')
                    if (trimmed.startsWith("{")) {
                        val bOpen = close + 1 + (rest.length - trimmed.length)
                        val bClose = ScriptText.matchBrace(body, bOpen)
                        if (bClose > 0) { closure = body.substring(bOpen + 1, bClose); idx = bClose + 1 }
                    }
                    parseNotations(expr, ev, warns, closure).forEach { out += DeclaredDependency(conf, it) }
                } else {
                    val lineEnd = body.indexOf('\n', argStart).let { if (it < 0) body.length else it }
                    var line = body.substring(argStart, lineEnd).trim()
                    var closure = ""
                    idx = lineEnd
                    val braceAt = line.indexOf('{')
                    if (braceAt >= 0 && !ScriptText.inString(line, braceAt)) {
                        val bOpen = argStart + body.substring(argStart).indexOf('{')
                        val bClose = ScriptText.matchBrace(body, bOpen)
                        if (bClose > 0) { closure = body.substring(bOpen + 1, bClose); idx = bClose + 1 }
                        line = line.substring(0, braceAt).trim().removeSuffix(",").trim()
                        if (line.startsWith("(") && line.endsWith(")")) line = line.substring(1, line.length - 1)
                    }
                    parseNotations(line, ev, warns, closure).forEach { out += DeclaredDependency(conf, it) }
                }
            }
        }
        return out
    }

    private fun parseExcludes(body: String, ev: Evaluator): List<Pair<String?, String?>> {
        val out = ArrayList<Pair<String?, String?>>()
        Regex("""exclude\s*\(?([^\n)]*)\)?""").findAll(body).forEach { m ->
            var g: String? = null; var mod: String? = null
            for (a in ScriptText.splitArgs(m.groupValues[1])) {
                val kv = a.split(Regex("""\s*[:=]\s*"""), limit = 2)
                if (kv.size == 2) {
                    when (kv[0].trim()) {
                        "group" -> g = ev.eval(kv[1])
                        "module" -> mod = ev.eval(kv[1])
                    }
                }
            }
            if (g != null || mod != null) out += g to mod
        }
        return out
    }

    private fun parseNotations(exprRaw: String, ev: Evaluator, warns: MutableList<String>, closure: String): List<DepNotation> {
        val expr = exprRaw.trim()
        val excludes = parseExcludes(closure, ev)
        val transitive = !Regex("""(?:isTransitive|transitive)\s*=\s*false""").containsMatchIn(closure)
        fun module(s: String): DepNotation.Module? {
            val ext = s.substringAfter('@', "").ifEmpty { null }
            val p = s.substringBefore('@').split(':')
            if (p.size < 2) return null
            return DepNotation.Module(p[0], p[1], p.getOrNull(2)?.ifEmpty { null }, p.getOrNull(3), ext, excludes, transitive)
        }
        fun catalogLib(alias: String): DepNotation.Module? = catalog.library(alias)?.let { DepNotation.Module(it.group, it.name, it.version, excludes = excludes, transitive = transitive) }

        ScriptText.stringLiteral(expr)?.let { s -> return listOfNotNull(module(ev.interpolate(s))) }
        Regex("""^(enforcedPlatform|platform)\((.*)\)$""").matchEntire(expr)?.let { m ->
            return parseNotations(m.groupValues[2], ev, warns, "").mapNotNull { (it as? DepNotation.Module)?.let { mod -> DepNotation.Platform(mod) } }
        }
        Regex("""^project\(\s*(?:path\s*:\s*|path\s*=\s*)?["']([^"']+)["'].*\)$""").matchEntire(expr)?.let { return listOf(DepNotation.ProjectRef(it.groupValues[1])) }
        Regex("""^projects\.([\w.]+)$""").matchEntire(expr)?.let { m ->
            // Type-safe project accessors: projects.core.data -> :core:data (kebab-case reconstruction is best-effort)
            return listOf(DepNotation.ProjectRef(":" + m.groupValues[1].split('.').joinToString(":") { it.replace(Regex("([a-z])([A-Z])"), "$1-$2").lowercase() }))
        }
        Regex("""^libs\.bundles\.([\w.]+)$""").matchEntire(expr)?.let { m ->
            return catalog.bundle(m.groupValues[1]).map { DepNotation.Module(it.group, it.name, it.version, excludes = excludes) }
        }
        Regex("""^libs\.([\w.]+?)(?:\.get\(\))?$""").matchEntire(expr)?.let { m ->
            catalogLib(m.groupValues[1])?.let { return listOf(it) }
            warns += "Unknown version catalog entry: $expr"
            return listOf(DepNotation.Unsupported(expr))
        }
        Regex("""^kotlin\(\s*["']([\w\-]+)["']\s*(?:,\s*["']([^"']+)["'])?\s*\)$""").matchEntire(expr)?.let { m ->
            return listOf(DepNotation.Module("org.jetbrains.kotlin", "kotlin-" + m.groupValues[1], m.groupValues[2].ifEmpty { null }, excludes = excludes))
        }
        Regex("""^files\((.*)\)$""").matchEntire(expr)?.let { m ->
            return listOf(DepNotation.Files(ScriptText.splitArgs(m.groupValues[1]).mapNotNull { ScriptText.stringLiteral(it) ?: ev.eval(it) }))
        }
        if (expr.startsWith("fileTree(")) {
            val inner = expr.removePrefix("fileTree(").removeSuffix(")")
            val dir = Regex("""(?:dir|"dir")\s*(?::|to|=)\s*["']([^"']+)["']""").find(inner)?.groupValues?.get(1)
                ?: ScriptText.splitArgs(inner).firstOrNull()?.let { ScriptText.stringLiteral(it) } ?: "libs"
            fun list(key: String) = Regex("""(?:$key|"$key")\s*(?::|to|=)\s*(?:listOf\(|\[)([^\])]*)""").find(inner)?.groupValues?.get(1)
                ?.let { s -> ScriptText.splitArgs(s).mapNotNull { ScriptText.stringLiteral(it) } }
                ?: Regex("""(?:$key|"$key")\s*(?::|to|=)\s*["']([^"']+)["']""").find(inner)?.groupValues?.get(1)?.let { listOf(it) }
                ?: emptyList()
            return listOf(DepNotation.FileTree(dir, list("include").ifEmpty { listOf("*.jar") }, list("exclude")))
        }
        if (expr.contains("group") && expr.contains("name")) {
            val map = HashMap<String, String>()
            for (a in ScriptText.splitArgs(expr)) {
                val kv = a.split(Regex("""\s*[:=]\s*"""), limit = 2)
                if (kv.size == 2) ev.eval(kv[1])?.let { map[kv[0].trim()] = it }
            }
            if (map["group"] != null && map["name"] != null) {
                return listOf(DepNotation.Module(map["group"]!!, map["name"]!!, map["version"], map["classifier"], map["ext"], excludes, transitive))
            }
        }
        ev.eval(expr)?.let { v -> module(v)?.let { return listOf(it) } }
        // Multiple comma-separated notations (Groovy: implementation 'a:b:c', 'd:e:f')
        val parts = ScriptText.splitArgs(expr)
        if (parts.size > 1) return parts.flatMap { parseNotations(it, ev, warns, closure) }
        warns += "Unsupported dependency notation: $expr"
        return listOf(DepNotation.Unsupported(expr))
    }

    /** Collects `val x = ...`, `def x = ...`, `ext.x = ...`, `ext { x = ... }` symbol definitions. */
    private fun collectSymbols(script: ScriptText, parent: Map<String, String>): Map<String, String> {
        val symbols = HashMap<String, String>()
        val ev = Evaluator(HashMap(parent).also { it.putAll(symbols) })
        val t = script.text
        Regex("""(?m)^\s*(?:val|var|def|final\s+def|String|int)\s+(\w+)\s*(?::\s*\w+\??)?\s*=\s*([^\n]+)""").findAll(t).forEach { m ->
            Evaluator(HashMap(parent).also { it.putAll(symbols) }).eval(m.groupValues[2])?.let { symbols[m.groupValues[1]] = it }
        }
        Regex("""(?m)^\s*(?:ext|project\.ext|rootProject\.ext)\.(\w+)\s*=\s*([^\n]+)""").findAll(t).forEach { m ->
            ev.eval(m.groupValues[2])?.let { symbols[m.groupValues[1]] = it }
        }
        Regex("""(?m)(?:extra|ext)\[\s*["'](\w+)["']\s*]\s*=\s*([^\n]+)""").findAll(t).forEach { m ->
            ev.eval(m.groupValues[2])?.let { symbols[m.groupValues[1]] = it }
        }
        Regex("""(?m)extra\.set\(\s*["'](\w+)["']\s*,\s*([^\n]+)\)""").findAll(t).forEach { m ->
            ev.eval(m.groupValues[2])?.let { symbols[m.groupValues[1]] = it }
        }
        script.blocks("ext").forEach { b ->
            Regex("""(?m)^\s*(?:set\(\s*["'])?(\w+)["']?\s*(?:=|,)\s*([^\n]+?)\)?\s*$""").findAll(b.body).forEach { m ->
                Evaluator(HashMap(parent).also { it.putAll(symbols) }).eval(m.groupValues[2])?.let { symbols[m.groupValues[1]] = it }
            }
        }
        return symbols
    }

    /** Evaluates the small subset of Groovy/Kotlin expressions found in Android build files. */
    inner class Evaluator(private val symbols: Map<String, String>) {
        fun interpolate(s: String): String =
            Regex("""\$\{([^}]+)\}|\$(\w+)""").replace(s) { m -> eval(m.groupValues[1].ifEmpty { m.groupValues[2] }) ?: m.value }

        fun eval(rawExpr: String?): String? {
            if (rawExpr == null) return null
            var e = rawExpr.trim().removeSuffix(";").trim()
            if (e.isEmpty()) return null
            // Strip conversions.
            e = e.replace(Regex("""\.(toInt|toInteger|toString|toLong|trim)\(\)|\.get\(\)|\s+as\s+(Integer|int|String)\b"""), "")
                .replace(Regex("""^(Integer\.parseInt|Integer\.valueOf|String\.valueOf)\((.*)\)$"""), "$2").trim()
            if (e.startsWith("(") && e.endsWith(")") && ScriptText.matchBrace(e, 0) == e.length - 1) return eval(e.substring(1, e.length - 1))
            ScriptText.stringLiteral(e)?.let { return interpolate(it) }
            if (e.matches(Regex("""-?\d+[Ll]?"""))) return e.trimEnd('L', 'l')
            if (e == "true" || e == "false") return e
            Regex("""^JavaVersion\.VERSION_(?:1_)?(\d+)$""").matchEntire(e)?.let { return it.groupValues[1].let { v -> if (v == "8") "1.8" else v } }
            Regex("""^JvmTarget\.(?:fromTarget\(\s*["']([\d.]+)["']\s*\)|JVM_(?:1_)?(\d+))$""").matchEntire(e)?.let { return it.groupValues[1].ifEmpty { it.groupValues[2] } }
            Regex("""^["']?([\d.]+)["']?$""").matchEntire(e)?.let { return it.groupValues[1] }
            Regex("""^libs\.versions\.([\w.]+)$""").matchEntire(e)?.let { return catalog.version(it.groupValues[1]) }
            Regex("""^(?:project\.|rootProject\.)?(?:property|findProperty)\(\s*["']([^"']+)["']\s*\)$""").matchEntire(e)?.let { return gradleProps.getProperty(it.groupValues[1]) }
            Regex("""^providers\.gradleProperty\(\s*["']([^"']+)["']\s*\)$""").matchEntire(e)?.let { return gradleProps.getProperty(it.groupValues[1]) }
            Regex("""^(?:project\.)?properties\[\s*["']([^"']+)["']\s*]$""").matchEntire(e)?.let { return gradleProps.getProperty(it.groupValues[1]) }
            Regex("""^(?:rootProject\.|project\.)?(?:ext|extra)(?:\.get\(\s*["'](\w+)["']\s*\)|\[\s*["'](\w+)["']\s*]|\.(\w+))$""").matchEntire(e)?.let { m ->
                val k = m.groupValues.drop(1).first { it.isNotEmpty() }
                return symbols[k] ?: rootSymbols[k]
            }
            Regex("""^(?:rootProject\.|project\.)(\w+)$""").matchEntire(e)?.let { return symbols[it.groupValues[1]] ?: rootSymbols[it.groupValues[1]] }
            externalValues[e]?.let { return it }
            symbols[e]?.let { return it }
            gradleProps.getProperty(e)?.let { return it }
            // Elvis / null-coalescing: a ?: b, a ?: "b"
            if (e.contains("?:")) return e.split("?:").firstNotNullOfOrNull { eval(it) }
            // String concatenation "a" + b
            if (e.contains('+')) {
                val parts = e.split('+').map { eval(it) }
                if (parts.all { it != null }) {
                    return if (parts.all { it!!.toIntOrNull() != null }) parts.sumOf { it!!.toInt() }.toString() else parts.joinToString("")
                }
            }
            return null
        }
    }

    fun warnings(): List<String> = warnings
}
