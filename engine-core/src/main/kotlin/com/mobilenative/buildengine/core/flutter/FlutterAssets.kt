package com.mobilenative.buildengine.core.flutter

import com.mobilenative.buildengine.core.model.BuildException
import com.mobilenative.buildengine.core.util.Json
import com.mobilenative.buildengine.core.util.yList
import com.mobilenative.buildengine.core.util.yMap
import com.mobilenative.buildengine.core.util.yStr
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPOutputStream

/**
 * Builds the `flutter_assets` directory exactly like `flutter assemble` does for Android:
 * declared assets (+ resolution variants such as `2.0x/`), fonts, `AssetManifest.bin`
 * (StandardMessageCodec encoded), `FontManifest.json`, `NOTICES.Z` (gzip) and, when
 * `uses-material-design` is set, the Material Icons font and precompiled SDK shaders.
 */
class FlutterAssets(
    private val flutter: com.mobilenative.buildengine.core.toolchain.FlutterToolchain,
    private val warn: (String) -> Unit,
) {
    private val variantDir = Regex("""^(\d+(\.\d*)?)x$""")

    data class Result(val assetCount: Int, val fontFamilies: Int)

    fun assemble(root: DartPackage, packages: List<DartPackage>, out: File): Result {
        out.mkdirs()
        val manifest = sortedMapOf<String, MutableList<String>>()
        val fonts = ArrayList<Map<String, Any?>>()
        var count = 0

        fun addAsset(key: String, file: File) {
            val dst = File(out, key)
            dst.parentFile.mkdirs()
            file.copyTo(dst, overwrite = true)
            count++
        }

        fun collect(pkg: DartPackage, isRoot: Boolean) {
            val fl = pkg.pubspec.yMap("flutter") ?: return
            val prefix = if (isRoot) "" else "packages/${pkg.name}/"
            for (entry in fl.yList("assets").orEmpty()) {
                val path = when (entry) {
                    is String -> entry
                    is Map<*, *> -> {
                        if (entry["flavors"] != null) { warn("Asset flavors are ignored (${entry["path"]})"); }
                        if (entry["transformers"] != null) throw BuildException("assets", "Asset transformers are not supported (${entry["path"]})")
                        entry["path"] as? String
                    }
                    else -> null
                } ?: continue
                val src = File(pkg.root, path)
                if (path.endsWith("/")) {
                    if (!src.isDirectory) throw BuildException("assets", "Asset directory not found: ${pkg.name}/$path")
                    src.listFiles().orEmpty().filter { it.isFile && !it.name.startsWith(".") }.sortedBy { it.name }.forEach { f ->
                        addMain(prefix + path + f.name, f, manifest, ::addAsset)
                    }
                } else {
                    if (!src.isFile && variantsOf(src).isEmpty()) throw BuildException("assets", "Asset not found: ${pkg.name}/$path")
                    addMain(prefix + path, src, manifest, ::addAsset)
                }
            }
            for (fam in fl.yList("fonts").orEmpty()) {
                val family = fam.yStr("family") ?: continue
                val list = ArrayList<Map<String, Any?>>()
                for (font in fam.yList("fonts").orEmpty()) {
                    val asset = font.yStr("asset") ?: continue
                    val src = File(pkg.root, asset)
                    if (!src.isFile) throw BuildException("assets", "Font not found: ${pkg.name}/$asset")
                    val key = prefix + asset
                    if (key !in manifest) { addAsset(key, src); manifest[key] = mutableListOf(key) }
                    list += linkedMapOf<String, Any?>("asset" to key).apply {
                        font.yStr("weight")?.toIntOrNull()?.let { put("weight", it) }
                        font.yStr("style")?.let { put("style", it) }
                    }
                }
                fonts += linkedMapOf("family" to prefix + family, "fonts" to list)
            }
            if (isRoot && fl.yList("shaders").orEmpty().isNotEmpty()) {
                throw BuildException("assets", "Custom fragment shaders (flutter: shaders:) need impellerc, which is not part of the on-device toolchain.")
            }
        }

        collect(root, true)
        packages.filter { it.name != root.name }.forEach { collect(it, false) }

        val material = root.pubspec.yMap("flutter")?.get("uses-material-design")?.toString() == "true"
        if (material) {
            val font = flutter.materialIconsFont
            if (font == null || !font.isFile) {
                warn("uses-material-design is set but the Material Icons font is not in the embedded SDK; icons will not render")
            } else {
                addAsset("fonts/MaterialIcons-Regular.otf", font)
                manifest["fonts/MaterialIcons-Regular.otf"] = mutableListOf("fonts/MaterialIcons-Regular.otf")
                fonts.add(0, linkedMapOf("family" to "MaterialIcons", "fonts" to listOf(mapOf("asset" to "fonts/MaterialIcons-Regular.otf"))))
            }
            for ((key, file) in flutter.precompiledShaders) {
                addAsset(key, file)
                manifest[key] = mutableListOf(key)
            }
        }

        File(out, "AssetManifest.bin").writeBytes(assetManifestBin(manifest))
        File(out, "FontManifest.json").writeText(Json.write(fonts))
        File(out, "NOTICES.Z").writeBytes(gzip(licenses(packages).toByteArray(Charsets.UTF_8)))
        return Result(count, fonts.size)
    }

    private fun variantsOf(main: File): List<File> {
        val dir = main.parentFile ?: return emptyList()
        return dir.listFiles().orEmpty().filter { it.isDirectory && variantDir.matches(it.name) }.sortedBy { it.name }
            .map { File(it, main.name) }.filter { it.isFile }
    }

    private fun addMain(key: String, file: File, manifest: MutableMap<String, MutableList<String>>, add: (String, File) -> Unit) {
        if (key in manifest) return
        val variants = ArrayList<String>()
        if (file.isFile) { add(key, file); variants += key }
        val keyDir = key.substringBeforeLast('/', "")
        for (v in variantsOf(file)) {
            val vKey = (if (keyDir.isEmpty()) "" else "$keyDir/") + v.parentFile.name + "/" + v.name
            add(vKey, v)
            variants += vKey
        }
        manifest[key] = variants
    }

    /** `Map<String, List<Map<String, Object>>>` → StandardMessageCodec bytes (as AssetManifest.bin). */
    fun assetManifestBin(manifest: Map<String, List<String>>): ByteArray {
        val value = manifest.mapValues { (_, variants) ->
            variants.map { v ->
                val m = linkedMapOf<String, Any?>("asset" to v)
                val dir = v.split('/').let { if (it.size > 1) it[it.size - 2] else "" }
                variantDir.matchEntire(dir)?.let { m["dpr"] = it.groupValues[1].toDouble() }
                m
            }
        }
        return StandardMessageCodec.encode(value)
    }

    private fun licenses(packages: List<DartPackage>): String {
        val sep = "\n" + "-".repeat(80) + "\n"
        return packages.sortedBy { it.name }.mapNotNull { p ->
            val lic = listOf("LICENSE", "LICENSE.md", "LICENSE.txt", "COPYING").map { File(p.root, it) }.firstOrNull { it.isFile } ?: return@mapNotNull null
            p.name + "\n\n" + lic.readText().trim()
        }.joinToString(sep)
    }

    private fun gzip(bytes: ByteArray): ByteArray = ByteArrayOutputStream().also { bo -> GZIPOutputStream(bo).use { it.write(bytes) } }.toByteArray()
}

/** Encoder compatible with Flutter's `StandardMessageCodec` (little endian, as on all Android ABIs). */
object StandardMessageCodec {
    fun encode(value: Any?): ByteArray {
        val out = ByteArrayOutputStream()
        write(out, value)
        return out.toByteArray()
    }

    private fun size(out: ByteArrayOutputStream, n: Int) {
        when {
            n < 254 -> out.write(n)
            n <= 0xffff -> { out.write(254); out.write(n and 0xff); out.write(n ushr 8) }
            else -> { out.write(255); for (i in 0 until 4) out.write((n ushr (8 * i)) and 0xff) }
        }
    }

    private fun write(out: ByteArrayOutputStream, v: Any?) {
        when (v) {
            null -> out.write(0)
            true -> out.write(1)
            false -> out.write(2)
            is Int -> { out.write(3); out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()) }
            is Long -> { out.write(4); out.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(v).array()) }
            is Double -> {
                out.write(6)
                while (out.size() % 8 != 0) out.write(0)
                out.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putDouble(v).array())
            }
            is String -> { val b = v.toByteArray(Charsets.UTF_8); out.write(7); size(out, b.size); out.write(b) }
            is List<*> -> { out.write(12); size(out, v.size); v.forEach { write(out, it) } }
            is Map<*, *> -> { out.write(13); size(out, v.size); v.forEach { (k, x) -> write(out, k); write(out, x) } }
            else -> throw IllegalArgumentException("Unsupported value ${v.javaClass}")
        }
    }
}
