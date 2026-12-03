package com.mobilenative.buildengine.core.android

import com.mobilenative.buildengine.core.model.BuildException
import com.mobilenative.buildengine.core.model.BuildListener
import com.mobilenative.buildengine.core.model.LogLevel
import com.mobilenative.buildengine.core.process.DiagnosticParsers
import com.mobilenative.buildengine.core.process.ProcessRunner
import com.mobilenative.buildengine.core.process.ProcessSpec
import com.mobilenative.buildengine.core.toolchain.Toolchain
import com.mobilenative.buildengine.core.util.Hashing
import java.io.File

private fun quoteArg(a: String) = "\"" + a.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

/**
 * Writes an @argfile. kotlinc/ECJ/javac use shell-like quoting; D8/R8 read one raw
 * argument per line ([quoted] = false).
 */
private fun writeArgFile(file: File, args: List<String>, quoted: Boolean = true): File {
    file.parentFile.mkdirs()
    if (!quoted && args.any { it.contains('\n') }) throw BuildException("setup", "Argument contains a line break: ${args.first { it.contains('\n') }}")
    file.writeText(args.joinToString("\n", postfix = "\n") { if (quoted) quoteArg(it) else it })
    return file
}

private fun Toolchain.jvmArgs(heapMb: Int = maxHeapMb): List<String> =
    listOf("-Xmx${heapMb}m", "-Xss8m", "-XX:+UseSerialGC", "-Dfile.encoding=UTF-8") + extraJvmArgs

/** Runs the Kotlin compiler (K2JVMCompiler) in a child JVM. */
class KotlinCompiler(private val tc: Toolchain, private val runner: ProcessRunner, private val listener: BuildListener) {
    data class Options(
        val sources: List<File>,
        /** Java sources visible to Kotlin for symbol resolution (compiled later by ECJ/javac). */
        val javaSourceRoots: List<File>,
        val classpath: List<File>,
        val output: File,
        val moduleName: String,
        val jvmTarget: String,
        val compose: Boolean,
        val parcelize: Boolean,
        val serialization: Boolean,
        val workDir: File,
        val extraArgs: List<String> = emptyList(),
    )

    fun compile(o: Options) {
        if (!tc.kotlin.compilerJar.isFile) throw BuildException("kotlin", "Kotlin compiler is missing from the toolchain (${tc.kotlin.compilerJar})")
        o.output.mkdirs()
        val args = ArrayList<String>()
        args += listOf("-d", o.output.path)
        args += listOf("-classpath", (listOf(tc.androidJar) + o.classpath).distinct().joinToString(File.pathSeparator) { it.path })
        args += listOf("-no-jdk", "-no-stdlib", "-no-reflect", "-Xdisable-default-scripting-plugin")
        args += listOf("-jvm-target", normalizeJvmTarget(o.jvmTarget))
        args += listOf("-module-name", o.moduleName)
        args += "-Xsuppress-version-warnings"
        if (o.compose) {
            if (!tc.kotlin.composePlugin.isFile) throw BuildException("kotlin", "Compose compiler plugin missing from toolchain")
            args += "-Xplugin=${tc.kotlin.composePlugin.path}"
        }
        if (o.parcelize && tc.kotlin.parcelizePlugin.isFile) args += "-Xplugin=${tc.kotlin.parcelizePlugin.path}"
        if (o.serialization && tc.kotlin.serializationPlugin.isFile) args += "-Xplugin=${tc.kotlin.serializationPlugin.path}"
        args += o.extraArgs
        args += o.sources.map { it.path }
        // Java files are passed for symbol resolution only; kotlinc does not compile them.
        args += o.javaSourceRoots.flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "java" }.toList() }.map { it.path }
        val argFile = writeArgFile(File(o.workDir, "kotlinc-${o.moduleName}.args"), args)
        listener.onLog(LogLevel.INFO, "kotlinc: compiling ${o.sources.size} Kotlin file(s) for ${o.moduleName}")
        val cmd = tc.java.command(
            tc.jvmArgs() + listOf("-Dkotlin.home=${tc.kotlin.home.path}", "-Didea.io.use.nio2=true", "-Dkotlin.colors.enabled=false",
                "-Didea.home.path=${tc.kotlin.home.path}", "-Djava.awt.headless=true"),
            tc.kotlin.compilerClasspath, "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", listOf("@${argFile.path}"))
        runner.runChecked(ProcessSpec(cmd, o.workDir, tc.java.environment, "kotlinc"), DiagnosticParsers.kotlin, stage = "Kotlin compilation")
    }

    private fun normalizeJvmTarget(t: String) = when (t) { "8", "1.8" -> "1.8"; else -> t }
}

private fun levelNumber(level: String): Double = level.removePrefix("1.").let { if (it == level) it.toDoubleOrNull() ?: 17.0 else 8.0 }

private val ecjLevelCache = HashMap<String, String>()

/** Highest source level an ECJ jar understands, detected from AST classes introduced with each Java release. */
internal fun ecjMaxLevel(ecj: File): String = synchronized(ecjLevelCache) {
    ecjLevelCache.getOrPut("${ecj.canonicalPath}:${ecj.length()}") {
        java.util.zip.ZipFile(ecj).use { z ->
            fun has(c: String) = z.getEntry("org/eclipse/jdt/internal/compiler/$c.class") != null
            when {
                has("ast/RecordPattern") -> "21"
                has("ast/RecordComponent") -> "17"
                has("ast/SwitchExpression") -> "11"
                has("ast/ModuleDeclaration") -> "9"
                else -> "1.8"
            }
        }
    }
}

/** Compiles Java sources with ECJ (on device) or the host javac. */
class JavaCompiler(private val tc: Toolchain, private val runner: ProcessRunner, private val listener: BuildListener) {
    fun compile(sources: List<File>, classpath: List<File>, output: File, javaLevel: String, workDir: File, tag: String) {
        if (sources.isEmpty()) return
        output.mkdirs()
        val requested = when (javaLevel) { "8", "1.8" -> "1.8"; "" -> "17"; else -> javaLevel.removePrefix("1.").let { if (it == "8") "1.8" else it } }
        val ecj = tc.ecjJar?.takeIf { it.isFile }
        var level = requested
        if (ecj != null) {
            val max = ecjMaxLevel(ecj)
            if (levelNumber(requested) > levelNumber(max)) {
                listener.onLog(LogLevel.WARN, "The bundled Eclipse compiler supports Java source level up to $max; compiling $tag " +
                    "(configured for Java $requested) at level $max. Java ${levelNumber(max).toInt() + 1}+ syntax (var, records, switch expressions, ...) will be reported as errors.")
                level = max
            }
        }
        val legacy = level == "1.8" || level.startsWith("1.")
        listener.onLog(LogLevel.INFO, "java: compiling ${sources.size} Java file(s) for $tag (language level $level)")
        val boot = listOfNotNull(tc.androidJar, tc.coreLambdaStubs?.takeIf { it.isFile }).joinToString(File.pathSeparator) { it.path }
        if (ecj != null) {
            val args = ArrayList<String>()
            args += listOf("-d", output.path, "-source", level, "-target", level, "-encoding", "UTF-8", "-nowarn", "-proc:none", "-preserveAllLocals")
            val cp = classpath.distinct()
            if (legacy) {
                args += listOf("-bootclasspath", boot)
                if (cp.isNotEmpty()) args += listOf("-classpath", cp.joinToString(File.pathSeparator) { it.path })
            } else {
                args += listOf("-classpath", (listOfNotNull(tc.androidJar, tc.coreLambdaStubs?.takeIf { it.isFile }) + cp).joinToString(File.pathSeparator) { it.path })
            }
            args += sources.map { it.path }
            val argFile = writeArgFile(File(workDir, "ecj-$tag.args"), args)
            val cmd = tc.java.command(tc.jvmArgs(), listOf(ecj), "org.eclipse.jdt.internal.compiler.batch.Main", listOf("@${argFile.path}"))
            runner.runChecked(ProcessSpec(cmd, workDir, tc.java.environment, "ecj"), DiagnosticParsers.Ecj(), stage = "Java compilation")
            return
        }
        val javac = tc.javac ?: throw BuildException("Java compilation",
            "The project contains Java sources but no Java compiler (ECJ) is bundled in the toolchain.")
        val args = ArrayList<String>()
        args += listOf("-d", output.path, "-encoding", "UTF-8", "-proc:none", "-nowarn", "-Xlint:none", "-g")
        if (legacy) args += listOf("-source", "8", "-target", "8", "-bootclasspath", boot, "-classpath", classpath.joinToString(File.pathSeparator) { it.path })
        else args += listOf("-source", level, "-target", level, "-classpath", (listOfNotNull(tc.androidJar, tc.coreLambdaStubs?.takeIf { it.isFile }) + classpath).joinToString(File.pathSeparator) { it.path })
        args += sources.map { it.path }
        val argFile = writeArgFile(File(workDir, "javac-$tag.args"), args)
        runner.runChecked(ProcessSpec(listOf(javac.path, "-J-Xmx${tc.maxHeapMb}m", "@${argFile.path}"), workDir, tool = "javac"), DiagnosticParsers.javac, stage = "Java compilation")
    }
}

/** D8 (dexing) and R8 (shrinking) from the bundled r8.jar. */
class Dexer(private val tc: Toolchain, private val runner: ProcessRunner, private val listener: BuildListener) {
    private fun r8(main: String, args: List<String>, workDir: File, tag: String) {
        val argFile = writeArgFile(File(workDir, "$tag.args"), args, quoted = false)
        val cmd = tc.java.command(tc.jvmArgs(), listOf(tc.r8Jar), main, listOf("@${argFile.path}"))
        runner.runChecked(ProcessSpec(cmd, workDir, tc.java.environment, if (main.endsWith("R8")) "r8" else "d8"), DiagnosticParsers.dexer,
            stage = if (main.endsWith("R8")) "R8 shrinking" else "Dexing")
    }

    /**
     * Pre-dexes an immutable library jar into the shared cache (intermediate mode, so the
     * result can be merged later). Returns the dex archive.
     */
    fun predexLibrary(jar: File, classpath: List<File>, minSdk: Int, debug: Boolean, workDir: File): Pair<File, File?> {
        val key = Hashing.sha256("${jar.canonicalPath}|${jar.length()}|${jar.lastModified()}|$minSdk|$debug|${tc.r8Jar.length()}").take(24)
        val dir = File(tc.cacheDir, "predex/$key")
        val out = File(dir, "classes.zip")
        val globals = File(dir, "globals.zip")
        if (out.isFile) return out to globals.takeIf { it.isFile }
        dir.mkdirs()
        val tmpOut = File(dir, "classes.tmp.zip")
        val tmpGlobals = File(dir, "globals.tmp.zip")
        val args = ArrayList<String>()
        args += listOf("--intermediate", "--min-api", minSdk.toString(), if (debug) "--debug" else "--release",
            "--lib", tc.androidJar.path, "--output", tmpOut.path, "--globals-output", tmpGlobals.path)
        classpath.filter { it != jar }.forEach { args += listOf("--classpath", it.path) }
        args += jar.path
        r8("com.android.tools.r8.D8", args, workDir, "d8-lib-$key")
        tmpOut.renameTo(out)
        if (tmpGlobals.isFile) tmpGlobals.renameTo(globals)
        return out to globals.takeIf { it.isFile }
    }

    /** Final D8 run: dexes project classes and merges pre-dexed archives into classes*.dex. */
    fun dexAndMerge(programJars: List<File>, predexed: List<Pair<File, File?>>, classpath: List<File>, minSdk: Int, debug: Boolean, outDir: File, workDir: File) {
        outDir.mkdirs()
        outDir.listFiles()?.forEach { it.delete() }
        val args = ArrayList<String>()
        args += listOf("--min-api", minSdk.toString(), if (debug) "--debug" else "--release", "--lib", tc.androidJar.path, "--output", outDir.path)
        classpath.forEach { args += listOf("--classpath", it.path) }
        predexed.mapNotNull { it.second }.forEach { args += listOf("--globals", it.path) }
        args += programJars.filter { it.exists() }.map { it.path }
        args += predexed.map { it.first.path }
        listener.onLog(LogLevel.INFO, "d8: dexing ${programJars.size} project archive(s) and merging ${predexed.size} library archive(s)")
        r8("com.android.tools.r8.D8", args, workDir, "d8-final")
        if (outDir.listFiles { f -> f.name.endsWith(".dex") }.isNullOrEmpty()) throw BuildException("Dexing", "D8 produced no classes.dex")
    }

    /** Full-program R8 (release + minifyEnabled). */
    fun r8Shrink(programJars: List<File>, libraryJars: List<File>, rules: List<File>, minSdk: Int, outDir: File, mapping: File, workDir: File) {
        outDir.mkdirs()
        outDir.listFiles()?.forEach { it.delete() }
        val args = ArrayList<String>()
        args += listOf("--release", "--min-api", minSdk.toString(), "--lib", tc.androidJar.path, "--output", outDir.path, "--pg-map-output", mapping.path)
        libraryJars.forEach { args += listOf("--lib", it.path) }
        rules.filter { it.isFile }.forEach { args += listOf("--pg-conf", it.path) }
        args += programJars.filter { it.exists() }.map { it.path }
        listener.onLog(LogLevel.INFO, "r8: shrinking and optimizing ${programJars.size} archive(s)")
        r8("com.android.tools.r8.R8", args, workDir, "r8")
    }

    companion object {
        /** Equivalent of AGP's proguard-android-optimize.txt defaults. */
        val DEFAULT_RULES = """
            -allowaccessmodification
            -dontusemixedcaseclassnames
            -keepattributes AnnotationDefault,RuntimeVisibleAnnotations,RuntimeVisibleParameterAnnotations,RuntimeVisibleTypeAnnotations,Signature,InnerClasses,EnclosingMethod
            -keepclasseswithmembernames,includedescriptorclasses class * { native <methods>; }
            -keepclassmembers public class * extends android.view.View { void set*(***); *** get*(); }
            -keepclassmembers class * extends android.app.Activity { public void *(android.view.View); }
            -keepclassmembers enum * { public static **[] values(); public static ** valueOf(java.lang.String); }
            -keepclassmembers class * implements android.os.Parcelable { public static final ** CREATOR; }
            -keep class * implements android.os.Parcelable { public static final ** CREATOR; }
            -keepclassmembers class **.R${'$'}* { public static <fields>; }
            -keepclassmembers class * { @android.webkit.JavascriptInterface <methods>; }
            -keep class androidx.annotation.Keep
            -keep @androidx.annotation.Keep class * {*;}
            -keepclasseswithmembers class * { @androidx.annotation.Keep <methods>; }
            -keepclasseswithmembers class * { @androidx.annotation.Keep <fields>; }
            -keepclasseswithmembers class * { @androidx.annotation.Keep <init>(...); }
            -dontnote android.support.**
            -dontnote androidx.**
            -dontwarn android.support.**
            -dontwarn org.jetbrains.annotations.**
            -dontwarn javax.annotation.**
            -dontwarn kotlin.**
        """.trimIndent()
    }
}
