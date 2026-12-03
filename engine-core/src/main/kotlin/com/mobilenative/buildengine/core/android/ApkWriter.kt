package com.mobilenative.buildengine.core.android

import com.mobilenative.buildengine.core.util.CancellationToken
import com.mobilenative.buildengine.core.util.IO_BUFFER
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.ZipFile

/**
 * ZIP writer producing zipalign-compatible APK/AAB archives: STORED entries start on a
 * 4-byte boundary, native libraries on a 16 KiB boundary (Android 15+ page-size
 * requirement). Large entries are compressed through a temp file instead of RAM.
 */
class ApkWriter(private val output: File, private val tmpDir: File, private val cancel: CancellationToken? = null) : AutoCloseable {
    private class Central(val name: ByteArray, val method: Int, val crc: Long, val csize: Long, val usize: Long, val offset: Long, val time: Int, val date: Int)

    private val counting = CountingOutputStream(BufferedOutputStream(FileOutputStream(output), IO_BUFFER))
    private val entries = ArrayList<Central>()
    private val names = HashSet<String>()

    // Fixed timestamp (1981-01-01) → reproducible output.
    private val dosTime = 0
    private val dosDate = (1 shl 5) or 1 or ((1981 - 1980) shl 9)

    fun contains(name: String) = name in names

    companion object {
        private val NO_COMPRESS_EXT = setOf("png", "jpg", "jpeg", "gif", "webp", "mp3", "ogg", "wav", "mp4", "m4a", "aac", "3gp", "mkv", "webm",
            "zip", "jar", "apk", "tflite", "lite", "arsc", "so", "otf", "ttf", "flac", "opus", "pb")

        fun shouldStore(name: String): Boolean = name == "resources.arsc" || name.substringAfterLast('.', "").lowercase() in NO_COMPRESS_EXT
    }

    fun addFile(name: String, file: File, compress: Boolean = !shouldStore(name)) {
        addStream(name, { file.inputStream() }, file.length(), compress)
    }

    fun addBytes(name: String, bytes: ByteArray, compress: Boolean = !shouldStore(name)) {
        addStream(name, { bytes.inputStream() }, bytes.size.toLong(), compress)
    }

    /** Adds every entry of another zip (e.g. aapt2's resources.ap_), keeping STORED entries stored. */
    fun addZipEntries(zip: File, rename: (String) -> String? = { it }) {
        ZipFile(zip).use { zf ->
            for (e in zf.entries().toList().sortedBy { it.name }) {
                if (e.isDirectory) continue
                val target = rename(e.name) ?: continue
                if (contains(target)) continue
                val stored = e.method == java.util.zip.ZipEntry.STORED || shouldStore(target)
                addStream(target, { zf.getInputStream(e) }, e.size, !stored)
            }
        }
    }

    fun addStream(name: String, open: () -> InputStream, size: Long, compress: Boolean) {
        cancel?.throwIfCancelled()
        require(names.add(name)) { "Duplicate APK entry $name" }
        val nameBytes = name.toByteArray(Charsets.UTF_8)
        // Pass 1: CRC (and compressed payload for DEFLATE).
        val crc = CRC32()
        var usize = 0L
        var compressedTmp: File? = null
        var compressedMem: ByteArray? = null
        if (compress) {
            val big = size > 8L * 1024 * 1024
            val sink: OutputStream = if (big) {
                compressedTmp = File.createTempFile("apkw", ".z", tmpDir.also { it.mkdirs() })
                BufferedOutputStream(FileOutputStream(compressedTmp!!), IO_BUFFER)
            } else ByteArrayOutputStream(maxOf(1024, (size / 2).toInt()))
            val deflater = Deflater(Deflater.DEFAULT_COMPRESSION, true)
            DeflaterOutputStream(sink, deflater, IO_BUFFER).use { dos ->
                open().use { input ->
                    val buf = ByteArray(IO_BUFFER)
                    while (true) { val n = input.read(buf); if (n < 0) break; crc.update(buf, 0, n); dos.write(buf, 0, n); usize += n }
                }
            }
            deflater.end()
            if (!big) compressedMem = (sink as ByteArrayOutputStream).toByteArray()
        } else {
            open().use { input ->
                val buf = ByteArray(IO_BUFFER)
                while (true) { val n = input.read(buf); if (n < 0) break; crc.update(buf, 0, n); usize += n }
            }
        }
        val csize = if (compress) compressedMem?.size?.toLong() ?: compressedTmp!!.length() else usize
        val method = if (compress) 8 else 0
        // Alignment padding via the local header's extra field.
        val offset = counting.count
        var extraLen = 0
        if (!compress) {
            val align = if (name.startsWith("lib/") && name.endsWith(".so")) 16384 else 4
            val dataStart = offset + 30 + nameBytes.size
            extraLen = ((align - (dataStart % align)) % align).toInt()
            if (extraLen in 1..3) extraLen += align // an extra field needs >= 4 bytes (id + size) when using the 0xD935 record
        }
        val out = counting
        writeInt(out, 0x04034b50)
        writeShort(out, if (compress) 20 else 10)
        writeShort(out, 0x0800) // UTF-8 names
        writeShort(out, method)
        writeShort(out, dosTime); writeShort(out, dosDate)
        writeInt(out, crc.value.toInt())
        writeInt(out, csize.toInt()); writeInt(out, usize.toInt())
        writeShort(out, nameBytes.size)
        writeShort(out, extraLen)
        out.write(nameBytes)
        if (extraLen > 0) {
            // Android zipalign extra field (ID 0xD935): u16 id, u16 size, u16 alignment, padding.
            writeShort(out, 0xD935)
            writeShort(out, extraLen - 4)
            if (extraLen >= 6) {
                writeShort(out, if (name.endsWith(".so")) 16384 else 4)
                repeat(extraLen - 6) { out.write(0) }
            } else repeat(extraLen - 4) { out.write(0) }
        }
        // Payload
        when {
            compressedMem != null -> out.write(compressedMem)
            compressedTmp != null -> { compressedTmp.inputStream().use { it.copyTo(out, IO_BUFFER) }; compressedTmp.delete() }
            else -> open().use { it.copyTo(out, IO_BUFFER) }
        }
        entries += Central(nameBytes, method, crc.value, csize, usize, offset, dosTime, dosDate)
    }

    override fun close() {
        val cdStart = counting.count
        val out = counting
        for (e in entries) {
            writeInt(out, 0x02014b50)
            writeShort(out, 0x0314) // made by
            writeShort(out, if (e.method == 8) 20 else 10)
            writeShort(out, 0x0800)
            writeShort(out, e.method)
            writeShort(out, e.time); writeShort(out, e.date)
            writeInt(out, e.crc.toInt())
            writeInt(out, e.csize.toInt()); writeInt(out, e.usize.toInt())
            writeShort(out, e.name.size)
            writeShort(out, 0); writeShort(out, 0) // extra, comment
            writeShort(out, 0); writeShort(out, 0) // disk, internal attrs
            writeInt(out, 0x81A4 shl 16) // external attrs: regular file, mode 0644 ("made by" = Unix)
            writeInt(out, e.offset.toInt())
            out.write(e.name)
        }
        val cdSize = counting.count - cdStart
        writeInt(out, 0x06054b50)
        writeShort(out, 0); writeShort(out, 0)
        writeShort(out, entries.size); writeShort(out, entries.size)
        writeInt(out, cdSize.toInt()); writeInt(out, cdStart.toInt())
        writeShort(out, 0)
        out.close()
    }

    private fun writeShort(o: OutputStream, v: Int) { o.write(v and 0xff); o.write((v ushr 8) and 0xff) }
    private fun writeInt(o: OutputStream, v: Int) { writeShort(o, v and 0xffff); writeShort(o, (v ushr 16) and 0xffff) }

    private class CountingOutputStream(private val out: OutputStream) : OutputStream() {
        var count = 0L
            private set
        override fun write(b: Int) { out.write(b); count++ }
        override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); count += len }
        override fun flush() = out.flush()
        override fun close() = out.close()
    }
}
