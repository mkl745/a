package com.mobilenative.buildengine.core.toolchain

import com.mobilenative.buildengine.core.util.CancellationToken
import com.mobilenative.buildengine.core.util.IO_BUFFER
import com.mobilenative.buildengine.core.util.isInside
import com.mobilenative.buildengine.core.util.toHex
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Paths
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Streaming tar reader (ustar + GNU long names + PAX paths). Entries are written directly
 * to disk with a fixed 64 KiB buffer, so multi-hundred-megabyte SDK archives never have
 * to be held in RAM.
 *
 * Entries carrying the PAX attribute `MNBE.repack=1` are jars whose entries were stored
 * uncompressed by scripts/prepare_toolchain.py so that the archive compressor (LZMA) can see
 * the class files; they are re-deflated while being written, restoring the original on-disk
 * size. Entries that were originally stored are tagged with extra field [ORIGINALLY_STORED].
 */
class TarExtractor(
    private val cancel: CancellationToken? = null,
    private val onEntry: (path: String, size: Long) -> Unit = { _, _ -> },
    /** If set, every regular file is hashed while being written. */
    private val onFileHashed: ((path: String, sha256: String) -> Unit)? = null,
) {
    data class Stats(var files: Int = 0, var dirs: Int = 0, var links: Int = 0, var bytes: Long = 0)

    fun extract(input: InputStream, dest: File): Stats {
        dest.mkdirs()
        val stats = Stats()
        val header = ByteArray(512)
        val buf = ByteArray(IO_BUFFER)
        var longName: String? = null
        var longLink: String? = null
        var paxPath: String? = null
        var paxLink: String? = null
        var paxSize: Long? = null
        var paxRepack = false
        var zeroBlocks = 0
        val hardLinks = ArrayList<Pair<File, File>>()

        while (true) {
            cancel?.throwIfCancelled()
            if (!readFully(input, header)) break
            if (header.all { it == 0.toByte() }) {
                if (++zeroBlocks >= 2) break else continue
            }
            zeroBlocks = 0
            verifyChecksum(header)
            val type = header[156].toInt().toChar()
            var size = paxSize ?: parseNumber(header, 124, 12)
            var name = paxPath ?: longName ?: headerName(header)
            val link = paxLink ?: longLink ?: cString(header, 157, 100)
            when (type) {
                'L' -> { longName = readString(input, size).trimEnd('\u0000'); continue }
                'K' -> { longLink = readString(input, size).trimEnd('\u0000'); continue }
                'x' -> {
                    val pax = parsePax(readString(input, size))
                    paxPath = pax["path"]; paxLink = pax["linkpath"]; paxSize = pax["size"]?.toLongOrNull()
                    paxRepack = pax["MNBE.repack"] == "1"
                    continue
                }
                'g' -> { skip(input, size); continue }
            }
            val repack = paxRepack
            longName = null; longLink = null; paxPath = null; paxLink = null; paxSize = null; paxRepack = false

            name = name.removePrefix("./")
            if (name.isEmpty() || name == ".") { skip(input, size); continue }
            val target = File(dest, name)
            if (!isInside(dest, target)) throw IOException("Archive entry escapes destination: $name")
            onEntry(name, size)
            when (type) {
                '5' -> { target.mkdirs(); stats.dirs++ ; skip(input, size) }
                '2' -> {
                    skip(input, size)
                    val resolved = File(target.parentFile, link)
                    if (link.startsWith("/") || !isInside(dest, resolved)) throw IOException("Unsafe symlink $name -> $link")
                    target.parentFile?.mkdirs()
                    Files.deleteIfExists(target.toPath())
                    Files.createSymbolicLink(target.toPath(), Paths.get(link))
                    stats.links++
                }
                '1' -> {
                    skip(input, size)
                    val src = File(dest, link.removePrefix("./"))
                    if (!isInside(dest, src)) throw IOException("Unsafe hard link $name -> $link")
                    hardLinks += src to target
                }
                '0', '\u0000', '7' -> {
                    target.parentFile?.mkdirs()
                    val md = if (onFileHashed != null) MessageDigest.getInstance("SHA-256") else null
                    if (repack) {
                        writeRepackedJar(input, size, target, md, name)
                    } else target.outputStream().use { out ->
                        var remaining = size
                        while (remaining > 0) {
                            cancel?.throwIfCancelled()
                            val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                            if (n < 0) throw EOFException("Truncated tar entry $name")
                            out.write(buf, 0, n)
                            md?.update(buf, 0, n)
                            remaining -= n
                        }
                    }
                    if (md != null) onFileHashed?.invoke(name, md.digest().toHex())
                    skipPadding(input, size)
                    val mode = parseNumber(header, 100, 8)
                    if (mode and 0b001_001_001L != 0L) target.setExecutable(true, false)
                    stats.files++
                    stats.bytes += size
                }
                else -> skip(input, size)
            }
            size = 0
        }
        for ((src, dst) in hardLinks) {
            dst.parentFile?.mkdirs()
            src.copyTo(dst, overwrite = true)
            stats.files++
        }
        return stats
    }

    /** Reads a jar with stored entries from the next [size] tar bytes and writes it re-deflated. */
    private fun writeRepackedJar(input: InputStream, size: Long, target: File, md: MessageDigest?, name: String) {
        val bounded = BoundedInput(input, size)
        FileOutputStream(target).use { fileOut ->
            val hashed: OutputStream = if (md == null) BufferedOutputStream(fileOut, IO_BUFFER)
                else DigestingOutput(BufferedOutputStream(fileOut, IO_BUFFER), md)
            val zin = ZipInputStream(bounded)
            val zout = ZipOutputStream(hashed)
            zout.setLevel(Deflater.DEFAULT_COMPRESSION)
            val buf = ByteArray(IO_BUFFER)
            while (true) {
                cancel?.throwIfCancelled()
                val e = zin.nextEntry ?: break
                val out = ZipEntry(e.name)
                if (e.time != -1L) out.time = e.time
                e.comment?.let { out.comment = it }
                if (isOriginallyStored(e.extra) || e.isDirectory) {
                    // STORED entries need size and CRC up front; these are small (resources.arsc, dirs).
                    val bytes = ByteArrayOutputStream()
                    while (true) { val n = zin.read(buf); if (n < 0) break; bytes.write(buf, 0, n) }
                    val data = bytes.toByteArray()
                    val crc = CRC32().apply { update(data) }
                    out.method = ZipEntry.STORED
                    out.size = data.size.toLong(); out.compressedSize = data.size.toLong(); out.crc = crc.value
                    zout.putNextEntry(out)
                    zout.write(data)
                } else {
                    out.method = ZipEntry.DEFLATED
                    zout.putNextEntry(out)
                    while (true) { val n = zin.read(buf); if (n < 0) break; zout.write(buf, 0, n) }
                }
                zout.closeEntry()
            }
            zout.finish()
            hashed.flush()
        }
        bounded.drain() // central directory of the stored jar
        if (bounded.remaining != 0L) throw EOFException("Truncated tar entry $name")
    }

    private fun isOriginallyStored(extra: ByteArray?): Boolean {
        if (extra == null) return false
        var i = 0
        while (i + 4 <= extra.size) {
            val id = (extra[i].toInt() and 0xff) or ((extra[i + 1].toInt() and 0xff) shl 8)
            val len = (extra[i + 2].toInt() and 0xff) or ((extra[i + 3].toInt() and 0xff) shl 8)
            if (id == ORIGINALLY_STORED) return true
            i += 4 + len
        }
        return false
    }

    /** Exposes exactly [size] bytes of the tar stream; close() is a no-op. */
    private class BoundedInput(private val src: InputStream, size: Long) : InputStream() {
        var remaining = size
            private set

        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = src.read()
            if (b < 0) throw EOFException("Truncated tar entry")
            remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val n = src.read(b, off, minOf(len.toLong(), remaining).toInt())
            if (n < 0) throw EOFException("Truncated tar entry")
            remaining -= n
            return n
        }

        override fun available(): Int = minOf(src.available().toLong(), remaining).toInt()

        fun drain() {
            val b = ByteArray(8192)
            while (remaining > 0) if (read(b, 0, b.size) < 0) break
        }

        override fun close() {}
    }

    private class DigestingOutput(out: OutputStream, private val md: MessageDigest) : FilterOutputStream(out) {
        override fun write(b: Int) { out.write(b); md.update(b.toByte()) }
        override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); md.update(b, off, len) }
    }

    private companion object {
        /** Zip extra-field id ("MN") marking entries that were STORED in the original jar. */
        const val ORIGINALLY_STORED = 0x4e4d
    }

    private fun headerName(h: ByteArray): String {
        val name = cString(h, 0, 100)
        val magic = cString(h, 257, 6)
        val prefix = if (magic.startsWith("ustar")) cString(h, 345, 155) else ""
        return if (prefix.isNotEmpty()) "$prefix/$name" else name
    }

    private fun verifyChecksum(h: ByteArray) {
        val stored = parseNumber(h, 148, 8)
        var sum = 0L
        for (i in 0 until 512) sum += if (i in 148 until 156) 32 else (h[i].toInt() and 0xff)
        if (stored != sum) throw IOException("Corrupt tar header (checksum mismatch)")
    }

    private fun parseNumber(h: ByteArray, off: Int, len: Int): Long {
        if (h[off].toInt() and 0x80 != 0) { // GNU base-256
            var v = 0L
            for (i in off + 1 until off + len) v = (v shl 8) or (h[i].toLong() and 0xff)
            return v
        }
        val s = cString(h, off, len).trim()
        return if (s.isEmpty()) 0 else s.toLong(8)
    }

    private fun cString(h: ByteArray, off: Int, len: Int): String {
        var end = off
        while (end < off + len && h[end] != 0.toByte()) end++
        return String(h, off, end - off, Charsets.UTF_8)
    }

    private fun parsePax(s: String): Map<String, String> {
        val m = HashMap<String, String>()
        var i = 0
        val bytes = s.toByteArray(Charsets.UTF_8)
        while (i < bytes.size) {
            var sp = i
            while (sp < bytes.size && bytes[sp] != ' '.code.toByte()) sp++
            if (sp >= bytes.size) break
            val len = String(bytes, i, sp - i).toIntOrNull() ?: break
            val record = String(bytes, sp + 1, len - (sp - i) - 2, Charsets.UTF_8)
            val eq = record.indexOf('=')
            if (eq > 0) m[record.substring(0, eq)] = record.substring(eq + 1)
            i += len
        }
        return m
    }

    private fun readString(input: InputStream, size: Long): String {
        val b = ByteArray(size.toInt())
        if (!readFully(input, b)) throw EOFException()
        skipPadding(input, size)
        return String(b, Charsets.UTF_8)
    }

    private fun skip(input: InputStream, size: Long) {
        var remaining = size + padding(size)
        val b = ByteArray(8192)
        while (remaining > 0) {
            val n = input.read(b, 0, minOf(b.size.toLong(), remaining).toInt())
            if (n < 0) throw EOFException()
            remaining -= n
        }
    }

    private fun padding(size: Long) = (512 - size % 512) % 512

    private fun skipPadding(input: InputStream, size: Long) {
        var p = padding(size)
        while (p > 0) {
            val n = input.skip(p)
            if (n <= 0) { if (input.read() < 0) throw EOFException(); p-- } else p -= n
        }
    }

    private fun readFully(input: InputStream, b: ByteArray): Boolean {
        var off = 0
        while (off < b.size) {
            val n = input.read(b, off, b.size - off)
            if (n < 0) {
                if (off == 0) return false
                throw EOFException("Truncated tar archive")
            }
            off += n
        }
        return true
    }
}
