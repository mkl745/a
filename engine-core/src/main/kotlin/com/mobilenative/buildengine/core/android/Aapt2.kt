package com.mobilenative.buildengine.core.android

import com.mobilenative.buildengine.core.process.DiagnosticParsers
import com.mobilenative.buildengine.core.process.ProcessRunner
import com.mobilenative.buildengine.core.process.ProcessSpec
import com.mobilenative.buildengine.core.toolchain.Toolchain
import com.mobilenative.buildengine.core.util.Hashing
import com.mobilenative.buildengine.core.util.deleteRecursivelySafe
import com.mobilenative.buildengine.core.util.walkFilesSorted
import java.io.File

/** Wrapper around the Android-host aapt2 binary. */
class Aapt2(private val toolchain: Toolchain, private val runner: ProcessRunner) {

    /**
     * Compiles a resource directory into a flat-file archive. Results for immutable inputs
     * (library AARs) are cached by content fingerprint.
     */
    fun compile(resDir: File, output: File, cacheable: Boolean, legacy: Boolean = false): File {
        val files = resDir.walkFilesSorted { !it.name.startsWith(".") }
        if (files.isEmpty()) return output.also { it.parentFile.mkdirs(); java.util.zip.ZipOutputStream(it.outputStream()).close() }
        if (cacheable) {
            val fp = Hashing.sha256(files.joinToString("\n") { "${it.path}|${it.length()}|${it.lastModified()}" }).take(24)
            val cached = File(toolchain.cacheDir, "aapt2-compiled/$fp.zip")
            if (cached.isFile) return cached
            cached.parentFile.mkdirs()
            val tmp = File(cached.path + ".tmp")
            run(resDir, tmp, legacy)
            tmp.renameTo(cached)
            return cached
        }
        output.parentFile.mkdirs()
        run(resDir, output, legacy)
        return output
    }

    private fun run(resDir: File, out: File, legacy: Boolean) {
        val cmd = toolchain.aapt2Command + listOf("compile", "--dir", resDir.path, "-o", out.path) + if (legacy) listOf("--legacy") else emptyList()
        val outcome = runner.run(ProcessSpec(cmd, tool = "aapt2"), DiagnosticParsers.aapt2)
        if (outcome.exitCode != 0 && !legacy) {
            // Libraries built with old AGP versions sometimes need --legacy.
            runner.runChecked(ProcessSpec(cmd + "--legacy", tool = "aapt2"), DiagnosticParsers.aapt2, stage = "resources")
        } else if (outcome.exitCode != 0) {
            runner.runChecked(ProcessSpec(cmd, tool = "aapt2"), DiagnosticParsers.aapt2, stage = "resources")
        }
    }

    data class LinkOptions(
        val manifest: File,
        val compiledInputs: List<File>,
        val output: File,
        val customPackage: String,
        val extraPackages: Collection<String>,
        val minSdk: Int,
        val targetSdk: Int,
        val versionCode: Int,
        val versionName: String,
        val debugMode: Boolean,
        val rTxt: File,
        val proguardRules: File,
        val protoFormat: Boolean = false,
        val assetDirs: List<File> = emptyList(),
        val extraArgs: List<String> = emptyList(),
    )

    fun link(o: LinkOptions) {
        o.output.parentFile.mkdirs()
        val args = ArrayList<String>()
        args += toolchain.aapt2Command
        args += listOf("link", "-I", toolchain.androidJar.path, "--manifest", o.manifest.path, "-o", o.output.path,
            "--auto-add-overlay", "--no-version-vectors",
            "--min-sdk-version", o.minSdk.toString(), "--target-sdk-version", o.targetSdk.toString(),
            "--version-code", o.versionCode.toString(), "--version-name", o.versionName,
            "--custom-package", o.customPackage,
            "--output-text-symbols", o.rTxt.path,
            "--proguard", o.proguardRules.path)
        if (o.extraPackages.isNotEmpty()) args += listOf("--extra-packages", o.extraPackages.distinct().joinToString(":"))
        if (o.debugMode) args += "--debug-mode"
        if (o.protoFormat) args += "--proto-format"
        o.assetDirs.filter { it.isDirectory }.forEach { args += listOf("-A", it.path) }
        args += o.extraArgs
        // Order = priority (lowest first) as overlays.
        for (f in o.compiledInputs) args += listOf("-R", f.path)
        runner.runChecked(ProcessSpec(args, tool = "aapt2"), DiagnosticParsers.aapt2, stage = "resources")
    }

    /** Converts a proto-format resource APK into binary format (used for AAB → universal checks). */
    fun convert(input: File, output: File, toBinary: Boolean) {
        runner.runChecked(ProcessSpec(toolchain.aapt2Command + listOf("convert", "--output-format", if (toBinary) "binary" else "proto",
            "-o", output.path, input.path), tool = "aapt2"), DiagnosticParsers.aapt2, stage = "resources")
    }

    fun clean(dir: File) = deleteRecursivelySafe(dir)
}
