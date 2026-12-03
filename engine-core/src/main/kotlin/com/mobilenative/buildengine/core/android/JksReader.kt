package com.mobilenative.buildengine.core.android

import com.mobilenative.buildengine.core.model.BuildException
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec

/**
 * Reader for Sun's legacy "JKS" keystore format.
 *
 * Android's security providers implement PKCS12 and BKS but not JKS, while many existing
 * upload keys were created as JKS by older Android Studio / keytool versions. The format and
 * its key protection (SHA-1 keystream, OID 1.3.6.1.4.1.42.2.17.1.1) are simple and stable,
 * so we read it directly instead of requiring users to convert their keys.
 */
object JksReader {
    private const val MAGIC = 0xFEEDFEED.toInt()
    private const val KEY_PROTECTOR_OID = "1.3.6.1.4.1.42.2.17.1.1"

    class Entry(val alias: String, val protectedKey: ByteArray, val chain: List<X509Certificate>)

    fun isJks(file: File): Boolean = runCatching {
        DataInputStream(file.inputStream().buffered()).use { it.readInt() == MAGIC }
    }.getOrDefault(false)

    /** Returns the private key entries. Verifies the store integrity digest with [storePassword]. */
    fun read(file: File, storePassword: CharArray): List<Entry> {
        val data = file.readBytes()
        val input = DataInputStream(ByteArrayInputStream(data))
        if (input.readInt() != MAGIC) throw BuildException("signing", "${file.name} is not a JKS keystore")
        val version = input.readInt()
        if (version != 1 && version != 2) throw BuildException("signing", "Unsupported JKS version $version in ${file.name}")
        val count = input.readInt()
        val cf = CertificateFactory.getInstance("X.509")
        fun readCert(): X509Certificate {
            if (version == 2) input.readUTF() // certificate type, always X.509
            val bytes = ByteArray(input.readInt()).also { input.readFully(it) }
            return cf.generateCertificate(ByteArrayInputStream(bytes)) as X509Certificate
        }
        val entries = ArrayList<Entry>()
        repeat(count) {
            when (val tag = input.readInt()) {
                1 -> {
                    val alias = input.readUTF()
                    input.readLong() // creation date
                    val key = ByteArray(input.readInt()).also { input.readFully(it) }
                    val chain = (0 until input.readInt()).map { readCert() }
                    entries += Entry(alias, key, chain)
                }
                2 -> { input.readUTF(); input.readLong(); readCert() }
                else -> throw BuildException("signing", "Corrupt JKS keystore ${file.name} (entry tag $tag)")
            }
        }
        val bodyLength = data.size - input.available()
        val expected = ByteArray(20).also { input.readFully(it) }
        val md = MessageDigest.getInstance("SHA-1")
        md.update(passwordBytes(storePassword))
        md.update("Mighty Aphrodite".toByteArray(Charsets.UTF_8))
        md.update(data, 0, bodyLength)
        if (!MessageDigest.isEqual(md.digest(), expected)) {
            throw BuildException("signing", "Unable to open keystore ${file.name}: keystore password was incorrect.")
        }
        return entries
    }

    /** Decrypts a JKS-protected key ("EncryptedPrivateKeyInfo" with Sun's key protector). */
    fun decryptKey(entry: Entry, keyPassword: CharArray): PrivateKey {
        val (oid, encrypted) = parseEncryptedPrivateKeyInfo(entry.protectedKey)
        if (oid != KEY_PROTECTOR_OID) throw BuildException("signing", "Key '${entry.alias}' uses unsupported JKS protection $oid")
        if (encrypted.size < 40) throw BuildException("signing", "Corrupt key entry '${entry.alias}'")
        val pw = passwordBytes(keyPassword)
        val salt = encrypted.copyOfRange(0, 20)
        val cipher = encrypted.copyOfRange(20, encrypted.size - 20)
        val check = encrypted.copyOfRange(encrypted.size - 20, encrypted.size)
        val plain = ByteArray(cipher.size)
        val sha = MessageDigest.getInstance("SHA-1")
        var digest = salt
        var pos = 0
        while (pos < cipher.size) {
            sha.update(pw); sha.update(digest)
            digest = sha.digest()
            for (i in digest.indices) {
                if (pos >= cipher.size) break
                plain[pos] = (cipher[pos].toInt() xor digest[i].toInt()).toByte()
                pos++
            }
        }
        sha.update(pw); sha.update(plain)
        if (!MessageDigest.isEqual(sha.digest(), check)) {
            throw BuildException("signing", "Wrong key password for alias '${entry.alias}'")
        }
        val spec = PKCS8EncodedKeySpec(plain)
        for (alg in listOf("RSA", "EC", "DSA")) {
            runCatching { return KeyFactory.getInstance(alg).generatePrivate(spec) }
        }
        throw BuildException("signing", "Unsupported private key algorithm for alias '${entry.alias}'")
    }

    private fun passwordBytes(p: CharArray): ByteArray {
        val out = ByteArray(p.size * 2)
        p.forEachIndexed { i, c -> out[2 * i] = (c.code shr 8).toByte(); out[2 * i + 1] = c.code.toByte() }
        return out
    }

    /** SEQUENCE { SEQUENCE { OID, params }, OCTET STRING } → (dotted OID, octets). */
    private fun parseEncryptedPrivateKeyInfo(der: ByteArray): Pair<String, ByteArray> {
        val r = Der(der)
        r.enter(0x30)
        val algEnd = r.enter(0x30)
        val oid = r.oid()
        r.pos = algEnd
        return oid to r.octets()
    }

    private class Der(val b: ByteArray) {
        var pos = 0
        private fun header(expectedTag: Int): Int {
            val tag = b[pos++].toInt() and 0xff
            if (tag != expectedTag) throw BuildException("signing", "Corrupt JKS key (DER tag $tag, expected $expectedTag)")
            var len = b[pos++].toInt() and 0xff
            if (len and 0x80 != 0) {
                val n = len and 0x7f
                len = 0
                repeat(n) { len = (len shl 8) or (b[pos++].toInt() and 0xff) }
            }
            return len
        }
        /** Enters a constructed value; returns its end offset. */
        fun enter(tag: Int): Int { val len = header(tag); return pos + len }
        fun octets(): ByteArray { val len = header(0x04); return b.copyOfRange(pos, pos + len).also { pos += len } }
        fun oid(): String {
            val len = header(0x06)
            val end = pos + len
            val first = b[pos++].toInt() and 0xff
            val parts = arrayListOf((first / 40).toLong(), (first % 40).toLong())
            var v = 0L
            while (pos < end) {
                val c = b[pos++].toInt() and 0xff
                v = (v shl 7) or (c and 0x7f).toLong()
                if (c and 0x80 == 0) { parts += v; v = 0 }
            }
            return parts.joinToString(".")
        }
    }
}
