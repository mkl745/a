package com.mobilenative.buildengine.core.android

import com.android.apksig.ApkSigner
import com.android.apksig.ApkVerifier
import com.mobilenative.buildengine.core.model.BuildException
import com.mobilenative.buildengine.core.model.SigningConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class SigningKey(val privateKey: PrivateKey, val certificates: List<X509Certificate>, val description: String)

/**
 * Creates and stores the engine's debug signing key: RSA-2048 with a self-signed X.509 v3
 * certificate (CN=Android Debug, valid 30 years), encoded with a tiny DER writer so it works
 * identically on Android (no sun.security.x509) and desktop JVMs.
 */
class DebugKeyManager(private val dir: File) {
    private val keyFile = File(dir, "debug.pk8")
    private val certFile = File(dir, "debug.x509.der")

    fun getOrCreate(): SigningKey {
        if (keyFile.isFile && certFile.isFile) {
            val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(keyFile.readBytes()))
            val cert = CertificateFactory.getInstance("X.509").generateCertificate(certFile.inputStream()) as X509Certificate
            return SigningKey(key, listOf(cert), "debug key (${cert.subjectX500Principal.name})")
        }
        dir.mkdirs()
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048, SecureRandom())
        val kp = kpg.generateKeyPair()
        val der = selfSignedCertificate(kp.public.encoded, kp.private, "Android Debug", 30)
        val cert = CertificateFactory.getInstance("X.509").generateCertificate(der.inputStream()) as X509Certificate
        cert.verify(kp.public)
        keyFile.writeBytes(kp.private.encoded)
        certFile.writeBytes(der)
        keyFile.setReadable(false, false); keyFile.setReadable(true, true)
        return SigningKey(kp.private, listOf(cert), "debug key (new)")
    }

    companion object {
        fun selfSignedCertificate(publicKeyInfo: ByteArray, key: PrivateKey, commonName: String, years: Int): ByteArray {
            val sha256WithRsa = Der.seq(Der.oid("1.2.840.113549.1.1.11"), Der.nul())
            val name = Der.seq(
                Der.set(Der.seq(Der.oid("2.5.4.6"), Der.printable("US"))),
                Der.set(Der.seq(Der.oid("2.5.4.10"), Der.utf8("Android"))),
                Der.set(Der.seq(Der.oid("2.5.4.3"), Der.utf8(commonName))),
            )
            val now = System.currentTimeMillis()
            val notBefore = Date(now - 24L * 3600 * 1000)
            val notAfter = Date(now + years * 365L * 24 * 3600 * 1000)
            val serial = BigInteger(64, SecureRandom()).abs().add(BigInteger.ONE)
            val tbs = Der.seq(
                Der.explicit(0, Der.integer(BigInteger.valueOf(2))),
                Der.integer(serial),
                sha256WithRsa,
                name,
                Der.seq(Der.time(notBefore), Der.time(notAfter)),
                name,
                publicKeyInfo,
            )
            val sig = Signature.getInstance("SHA256withRSA").apply { initSign(key); update(tbs) }.sign()
            return Der.seq(tbs, sha256WithRsa, Der.bitString(sig))
        }
    }
}

/** Minimal DER encoder (only what X.509 certificate generation needs). */
object Der {
    private fun tlv(tag: Int, content: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(tag)
        val len = content.size
        when {
            len < 0x80 -> out.write(len)
            len < 0x100 -> { out.write(0x81); out.write(len) }
            len < 0x10000 -> { out.write(0x82); out.write(len ushr 8); out.write(len and 0xff) }
            else -> { out.write(0x83); out.write(len ushr 16); out.write((len ushr 8) and 0xff); out.write(len and 0xff) }
        }
        out.write(content)
        return out.toByteArray()
    }

    private fun concat(parts: Array<out ByteArray>) = ByteArrayOutputStream().also { o -> parts.forEach { o.write(it) } }.toByteArray()
    fun seq(vararg parts: ByteArray) = tlv(0x30, concat(parts))
    fun set(vararg parts: ByteArray) = tlv(0x31, concat(parts))
    fun integer(v: BigInteger) = tlv(0x02, v.toByteArray())
    fun nul() = byteArrayOf(0x05, 0x00)
    fun utf8(s: String) = tlv(0x0c, s.toByteArray(Charsets.UTF_8))
    fun printable(s: String) = tlv(0x13, s.toByteArray(Charsets.US_ASCII))
    fun bitString(b: ByteArray) = tlv(0x03, byteArrayOf(0) + b)
    fun explicit(tagNo: Int, content: ByteArray) = tlv(0xa0 or tagNo, content)

    fun time(d: Date): ByteArray {
        val cal = java.util.Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { time = d }
        val utc = cal.get(java.util.Calendar.YEAR) < 2050
        val fmt = SimpleDateFormat(if (utc) "yyMMddHHmmss'Z'" else "yyyyMMddHHmmss'Z'", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        return tlv(if (utc) 0x17 else 0x18, fmt.format(d).toByteArray(Charsets.US_ASCII))
    }

    fun oid(dotted: String): ByteArray {
        val parts = dotted.split('.').map { it.toLong() }
        val out = ByteArrayOutputStream()
        out.write((parts[0] * 40 + parts[1]).toInt())
        for (p in parts.drop(2)) {
            val stack = ArrayList<Int>()
            var v = p
            stack += (v and 0x7f).toInt()
            v = v ushr 7
            while (v > 0) { stack += ((v and 0x7f) or 0x80).toInt(); v = v ushr 7 }
            stack.reversed().forEach { out.write(it) }
        }
        return tlv(0x06, out.toByteArray())
    }
}

object KeystoreLoader {
    fun load(cfg: SigningConfig.Keystore): SigningKey {
        if (!cfg.storeFile.isFile) throw BuildException("signing", "Keystore not found: ${cfg.storeFile}")
        // Legacy JKS (magic FEEDFEED): Android has no JKS provider, so read it ourselves everywhere.
        if (JksReader.isJks(cfg.storeFile)) {
            val entries = JksReader.read(cfg.storeFile, cfg.storePassword)
            val entry = (if (cfg.keyAlias.isBlank()) entries.firstOrNull() else entries.firstOrNull { it.alias.equals(cfg.keyAlias, ignoreCase = true) })
                ?: throw BuildException("signing", "Alias '${cfg.keyAlias}' not found or is not a private key entry in ${cfg.storeFile.name}. " +
                    "Available: ${entries.joinToString { it.alias }.ifEmpty { "none" }}")
            if (entry.chain.isEmpty()) throw BuildException("signing", "No certificate chain for alias '${entry.alias}'")
            return SigningKey(JksReader.decryptKey(entry, cfg.keyPassword), entry.chain, "keystore ${cfg.storeFile.name} (${entry.alias}, JKS)")
        }
        val types = listOfNotNull(cfg.storeType) + when (cfg.storeFile.extension.lowercase()) {
            "p12", "pfx" -> listOf("PKCS12")
            "bks" -> listOf("BKS")
            else -> listOf("PKCS12", "BKS")
        }
        var lastError: Exception? = null
        for (t in types.distinct()) {
            try {
                val ks = KeyStore.getInstance(t)
                cfg.storeFile.inputStream().use { ks.load(it, cfg.storePassword) }
                val alias = cfg.keyAlias.ifBlank { ks.aliases().toList().firstOrNull { ks.isKeyEntry(it) } ?: "" }
                val key = ks.getKey(alias, cfg.keyPassword) as? PrivateKey
                    ?: throw BuildException("signing", "Alias '$alias' not found or is not a private key entry in ${cfg.storeFile.name}")
                val chain = ks.getCertificateChain(alias)?.map { it as X509Certificate }
                    ?: throw BuildException("signing", "No certificate chain for alias '$alias'")
                return SigningKey(key, chain, "keystore ${cfg.storeFile.name} ($alias)")
            } catch (e: BuildException) {
                throw e
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw BuildException("signing", "Unable to open keystore ${cfg.storeFile.name}: ${lastError?.message}. " +
            "Supported formats: PKCS12, JKS and BKS. Check the passwords.", cause = lastError)
    }
}

class ApkSigning(private val log: (String) -> Unit) {
    fun signApk(input: File, output: File, key: SigningKey, minSdk: Int) {
        val signer = ApkSigner.SignerConfig.Builder("CERT", key.privateKey, key.certificates).build()
        val b = ApkSigner.Builder(listOf(signer))
            .setInputApk(input)
            .setOutputApk(output)
            .setMinSdkVersion(minSdk)
            .setV1SigningEnabled(minSdk < 24)
            .setV2SigningEnabled(true)
            .setV3SigningEnabled(true)
            .setDebuggableApkPermitted(true)
            .setCreatedBy("Mobile Native Build Engine")
        // Newer apksig versions: keep our 16 KiB native-library alignment.
        runCatching { b.javaClass.getMethod("setLibraryPageAlignmentBytes", Int::class.javaPrimitiveType).invoke(b, 16384) }
        runCatching { b.javaClass.getMethod("setAlignmentPreserved", Boolean::class.javaPrimitiveType).invoke(b, true) }
        try {
            b.build().sign()
        } catch (e: Exception) {
            throw BuildException("signing", "APK signing failed: ${e.message}", cause = e)
        }
        log("Signed with ${key.description} (v1=${minSdk < 24}, v2, v3)")
    }

    /** JAR (v1) signature for Android App Bundles, as produced by jarsigner. */
    fun signBundle(input: File, output: File, key: SigningKey) {
        val signer = ApkSigner.SignerConfig.Builder("CERT", key.privateKey, key.certificates).build()
        try {
            ApkSigner.Builder(listOf(signer)).setInputApk(input).setOutputApk(output)
                .setMinSdkVersion(1).setV1SigningEnabled(true).setV2SigningEnabled(false).setV3SigningEnabled(false)
                .setDebuggableApkPermitted(true).setCreatedBy("Mobile Native Build Engine").build().sign()
        } catch (e: Exception) {
            throw BuildException("signing", "App bundle signing failed: ${e.message}", cause = e)
        }
    }

    fun verify(apk: File, minSdk: Int): List<String> {
        val result = ApkVerifier.Builder(apk).setMinCheckedPlatformVersion(minSdk).build().verify()
        if (result.isVerified) {
            log("Signature verified: v1=${result.isVerifiedUsingV1Scheme} v2=${result.isVerifiedUsingV2Scheme} v3=${result.isVerifiedUsingV3Scheme}")
            return emptyList()
        }
        return result.allErrors.map { it.toString() }
    }
}
