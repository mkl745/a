package com.mobilenative.buildengine.core.android

import com.mobilenative.buildengine.core.gradle.BuildConfigField
import java.io.File
import java.io.FileOutputStream
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

/** Writes R classes (from aapt2's R.txt) and BuildConfig classes straight to a JAR. */
object RClassGenerator {
    data class Symbol(val type: String, val name: String, val intValue: Int?, val arrayValue: IntArray?)

    fun parseRTxt(file: File): Map<String, List<Symbol>> {
        val byType = LinkedHashMap<String, MutableList<Symbol>>()
        file.forEachLine { line ->
            if (line.isBlank()) return@forEachLine
            val parts = line.trim().split(' ', limit = 4)
            if (parts.size < 4) return@forEachLine
            val (kind, type, name, value) = parts
            val sym = if (kind == "int[]") {
                val inner = value.trim().removePrefix("{").removeSuffix("}").trim()
                val arr = if (inner.isEmpty()) IntArray(0) else inner.split(',').map { java.lang.Long.decode(it.trim()).toInt() }.toIntArray()
                Symbol(type, name, null, arr)
            } else Symbol(type, name, java.lang.Long.decode(value.trim()).toInt(), null)
            byType.getOrPut(type) { ArrayList() } += sym
        }
        return byType
    }

    /** Generates `<pkg>.R` for every package in [packages] into [jar]. */
    fun writeRJar(rTxt: File?, packages: Collection<String>, jar: File) {
        val symbols = rTxt?.takeIf { it.isFile }?.let { parseRTxt(it) } ?: emptyMap()
        jar.parentFile?.mkdirs()
        JarOutputStream(FileOutputStream(jar).buffered()).use { out ->
            for (pkg in packages.distinct()) {
                val base = pkg.replace('.', '/') + "/R"
                val outer = ClassFileWriter(base)
                for (type in symbols.keys) outer.innerClass("$base\$$type", base, type, ClassFileWriter.ACC_PUBLIC or ClassFileWriter.ACC_STATIC or ClassFileWriter.ACC_FINAL)
                put(out, "$base.class", outer.toByteArray())
                for ((type, syms) in symbols) put(out, "$base\$$type.class", typeClass(base, type, syms))
            }
        }
    }

    private fun put(out: JarOutputStream, name: String, bytes: ByteArray) {
        val e = JarEntry(name)
        e.time = 0
        out.putNextEntry(e)
        out.write(bytes)
        out.closeEntry()
    }

    private fun typeClass(base: String, type: String, syms: List<Symbol>): ByteArray {
        val cls = "$base\$$type"
        val w = ClassFileWriter(cls)
        w.innerClass(cls, base, type, ClassFileWriter.ACC_PUBLIC or ClassFileWriter.ACC_STATIC or ClassFileWriter.ACC_FINAL)
        val pubStatic = ClassFileWriter.ACC_PUBLIC or ClassFileWriter.ACC_STATIC or ClassFileWriter.ACC_FINAL
        val arrays = ArrayList<Symbol>()
        for (s in syms) {
            if (s.arrayValue != null) {
                // Not final: the arrays are assigned from synthetic helper methods (split to stay
                // below the 64 KiB method limit), which the verifier only allows for non-final fields.
                w.field(ClassFileWriter.ACC_PUBLIC or ClassFileWriter.ACC_STATIC, s.name, "[I")
                arrays += s
            } else w.field(pubStatic, s.name, "I", s.intValue!!)
        }
        if (arrays.isNotEmpty()) {
            val decode = "d"
            val decodeDesc = "(Ljava/lang/String;)[I"
            w.method(ClassFileWriter.ACC_PRIVATE or ClassFileWriter.ACC_STATIC or ClassFileWriter.ACC_SYNTHETIC, decode, decodeDesc, 6, 4, decodeMethod(w))
            val chunks = arrays.chunked(4000)
            val clinit = java.io.ByteArrayOutputStream()
            chunks.forEachIndexed { i, chunk ->
                val code = java.io.ByteArrayOutputStream()
                val decodeRef = w.methodRef(cls, decode, decodeDesc)
                for (s in chunk) {
                    val str = w.string(encode(s.arrayValue!!))
                    code.write(0x13); code.write(str ushr 8); code.write(str and 0xff) // ldc_w
                    code.write(0xb8); code.write(decodeRef ushr 8); code.write(decodeRef and 0xff) // invokestatic
                    val f = w.fieldRef(cls, s.name, "[I")
                    code.write(0xb3); code.write(f ushr 8); code.write(f and 0xff) // putstatic
                }
                code.write(0xb1)
                val name = "init$i"
                w.method(ClassFileWriter.ACC_PRIVATE or ClassFileWriter.ACC_STATIC or ClassFileWriter.ACC_SYNTHETIC, name, "()V", 2, 0, code.toByteArray())
                val ref = w.methodRef(cls, name, "()V")
                clinit.write(0xb8); clinit.write(ref ushr 8); clinit.write(ref and 0xff)
            }
            clinit.write(0xb1)
            w.method(ClassFileWriter.ACC_STATIC, "<clinit>", "()V", 0, 0, clinit.toByteArray())
        }
        return w.toByteArray()
    }

    private fun encode(values: IntArray): String {
        val sb = StringBuilder(values.size * 2)
        for (v in values) { sb.append((v ushr 16).toChar()); sb.append((v and 0xffff).toChar()) }
        return sb.toString()
    }

    /** static int[] d(String s) { int n=s.length()/2; int[] a=new int[n]; for(i..) a[i]=(s.charAt(2i)<<16)|s.charAt(2i+1); return a; } */
    private fun decodeMethod(w: ClassFileWriter): ByteArray {
        val length = w.methodRef("java/lang/String", "length", "()I")
        val charAt = w.methodRef("java/lang/String", "charAt", "(I)C")
        fun u2(v: Int) = intArrayOf(v ushr 8 and 0xff, v and 0xff)
        val code = intArrayOf(
            0x2a, 0xb6, *u2(length), 0x05, 0x6c, 0x3c, // n = s.length()/2
            0x1b, 0xbc, 0x0a, 0x4d,                    // a = new int[n]
            0x03, 0x3e,                                // i = 0
            0x1d, 0x1b, 0xa2, 0x00, 0x20,              // 13: if (i >= n) goto 47
            0x2c, 0x1d,                                // a, i
            0x2a, 0x1d, 0x05, 0x68, 0xb6, *u2(charAt), 0x10, 0x10, 0x78, // s.charAt(2i) << 16
            0x2a, 0x1d, 0x05, 0x68, 0x04, 0x60, 0xb6, *u2(charAt),        // s.charAt(2i+1)
            0x80, 0x4f,                                // ior; iastore
            0x84, 0x03, 0x01,                          // i++
            0xa7, 0xff, 0xe1,                          // goto 13
            0x2c, 0xb0,                                // return a
        )
        check(code.size == 49) { "decode method size ${code.size}" }
        return ByteArray(code.size) { code[it].toByte() }
    }

    /** Writes `<pkg>.BuildConfig` for each (package, fields) into [jar]. */
    fun writeBuildConfigJar(jar: File, configs: List<BuildConfigSpec>, warn: (String) -> Unit) {
        jar.parentFile?.mkdirs()
        JarOutputStream(FileOutputStream(jar).buffered()).use { out ->
            for (c in configs) {
                val cls = c.packageName.replace('.', '/') + "/BuildConfig"
                val w = ClassFileWriter(cls)
                val f = ClassFileWriter.ACC_PUBLIC or ClassFileWriter.ACC_STATIC or ClassFileWriter.ACC_FINAL
                w.field(f, "DEBUG", "Z", c.debug)
                if (c.isApp) {
                    w.field(f, "APPLICATION_ID", "Ljava/lang/String;", c.applicationId)
                } else {
                    w.field(f, "LIBRARY_PACKAGE_NAME", "Ljava/lang/String;", c.packageName)
                }
                w.field(f, "BUILD_TYPE", "Ljava/lang/String;", c.buildType)
                if (c.isApp) {
                    w.field(f, "VERSION_CODE", "I", c.versionCode)
                    w.field(f, "VERSION_NAME", "Ljava/lang/String;", c.versionName)
                }
                for (field in c.fields) {
                    val v = field.value.trim()
                    when (field.type) {
                        "String" -> w.field(f, field.name, "Ljava/lang/String;", unquote(v))
                        "int", "Integer" -> v.toIntOrNull()?.let { w.field(f, field.name, "I", it) } ?: warn("BuildConfig.${field.name}: cannot evaluate '$v'")
                        "long", "Long" -> v.trimEnd('L', 'l').toLongOrNull()?.let { w.field(f, field.name, "J", it) } ?: warn("BuildConfig.${field.name}: cannot evaluate '$v'")
                        "boolean", "Boolean" -> v.toBooleanStrictOrNull()?.let { w.field(f, field.name, "Z", it) } ?: warn("BuildConfig.${field.name}: cannot evaluate '$v'")
                        else -> warn("BuildConfig field type ${field.type} (${field.name}) is not supported and was skipped")
                    }
                }
                put(out, "$cls.class", w.toByteArray())
            }
        }
    }

    private fun unquote(v: String): String =
        if (v.length >= 2 && v.startsWith("\"") && v.endsWith("\"")) v.substring(1, v.length - 1).replace("\\\"", "\"").replace("\\\\", "\\") else v

    data class BuildConfigSpec(
        val packageName: String,
        val isApp: Boolean,
        val debug: Boolean,
        val buildType: String,
        val applicationId: String,
        val versionCode: Int,
        val versionName: String,
        val fields: List<BuildConfigField>,
    )
}
