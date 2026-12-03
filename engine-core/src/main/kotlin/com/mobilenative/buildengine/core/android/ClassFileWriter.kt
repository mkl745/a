package com.mobilenative.buildengine.core.android

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream

/**
 * Minimal JVM class-file writer used to emit R and BuildConfig classes directly as
 * bytecode (like the Android Gradle Plugin's R.jar), so pure-Kotlin projects never
 * need a Java compiler. Emits class file version 50 (Java 6) which does not require
 * StackMapTable frames; D8 and kotlinc both accept it.
 */
class ClassFileWriter(private val thisClass: String, private val superClass: String = "java/lang/Object", private val access: Int = ACC_PUBLIC or ACC_FINAL or ACC_SUPER) {
    companion object {
        const val ACC_PUBLIC = 0x0001
        const val ACC_PRIVATE = 0x0002
        const val ACC_STATIC = 0x0008
        const val ACC_FINAL = 0x0010
        const val ACC_SUPER = 0x0020
        const val ACC_SYNTHETIC = 0x1000
    }

    private val pool = ArrayList<ByteArray>()
    private val poolIndex = HashMap<String, Int>()
    private val fields = ArrayList<ByteArray>()
    private val methods = ArrayList<ByteArray>()
    private val innerClasses = ArrayList<IntArray>()

    private fun addEntry(key: String, size: Int = 1, bytes: () -> ByteArray): Int {
        poolIndex[key]?.let { return it }
        val idx = pool.size + 1 + countWide()
        pool.add(bytes())
        if (size == 2) pool.add(ByteArray(0)) // placeholder slot for long/double
        poolIndex[key] = idx
        return idx
    }

    private fun countWide() = 0 // indices computed from pool.size including placeholders

    private fun bytes(block: DataOutputStream.() -> Unit): ByteArray = ByteArrayOutputStream().also { DataOutputStream(it).block() }.toByteArray()

    fun utf8(s: String) = addEntry("U:$s") { bytes { writeByte(1); writeUTF(s) } }
    fun classRef(internalName: String): Int { val n = utf8(internalName); return addEntry("C:$internalName") { bytes { writeByte(7); writeShort(n) } } }
    fun string(s: String): Int { val n = utf8(s); return addEntry("S:$s") { bytes { writeByte(8); writeShort(n) } } }
    fun integer(v: Int) = addEntry("I:$v") { bytes { writeByte(3); writeInt(v) } }
    fun long(v: Long) = addEntry("J:$v", 2) { bytes { writeByte(5); writeLong(v) } }
    fun nameAndType(name: String, desc: String): Int { val n = utf8(name); val d = utf8(desc); return addEntry("NT:$name:$desc") { bytes { writeByte(12); writeShort(n); writeShort(d) } } }
    fun methodRef(owner: String, name: String, desc: String): Int {
        val c = classRef(owner); val nt = nameAndType(name, desc)
        return addEntry("M:$owner.$name$desc") { bytes { writeByte(10); writeShort(c); writeShort(nt) } }
    }
    fun fieldRef(owner: String, name: String, desc: String): Int {
        val c = classRef(owner); val nt = nameAndType(name, desc)
        return addEntry("F:$owner.$name$desc") { bytes { writeByte(9); writeShort(c); writeShort(nt) } }
    }

    /** Adds a field; [constant] (Int, Long, String, Boolean) produces a ConstantValue attribute. */
    fun field(access: Int, name: String, desc: String, constant: Any? = null) {
        val n = utf8(name); val d = utf8(desc)
        val cv = when (constant) {
            null -> -1
            is Int -> integer(constant)
            is Boolean -> integer(if (constant) 1 else 0)
            is Long -> long(constant)
            is String -> string(constant)
            else -> throw IllegalArgumentException("Unsupported constant $constant")
        }
        val cvName = if (cv >= 0) utf8("ConstantValue") else -1
        fields += bytes {
            writeShort(access); writeShort(n); writeShort(d)
            if (cv >= 0) { writeShort(1); writeShort(cvName); writeInt(2); writeShort(cv) } else writeShort(0)
        }
    }

    fun method(access: Int, name: String, desc: String, maxStack: Int, maxLocals: Int, code: ByteArray) {
        val n = utf8(name); val d = utf8(desc); val codeName = utf8("Code")
        methods += bytes {
            writeShort(access); writeShort(n); writeShort(d)
            writeShort(1)
            writeShort(codeName)
            writeInt(2 + 2 + 4 + code.size + 2 + 2)
            writeShort(maxStack); writeShort(maxLocals)
            writeInt(code.size); write(code)
            writeShort(0) // exception table
            writeShort(0) // attributes
        }
    }

    /** Records an InnerClasses entry (needed so compilers resolve R.string as a nested class). */
    fun innerClass(inner: String, outer: String, simpleName: String, access: Int) {
        innerClasses += intArrayOf(classRef(inner), classRef(outer), utf8(simpleName), access)
    }

    fun toByteArray(): ByteArray {
        val thisIdx = classRef(thisClass)
        val superIdx = classRef(superClass)
        val innerName = if (innerClasses.isNotEmpty()) utf8("InnerClasses") else -1
        val out = ByteArrayOutputStream()
        DataOutputStream(out).apply {
            writeInt(0xCAFEBABE.toInt())
            writeShort(0); writeShort(50)
            writeShort(pool.size + 1)
            pool.forEach { write(it) }
            writeShort(access); writeShort(thisIdx); writeShort(superIdx)
            writeShort(0) // interfaces
            writeShort(fields.size); fields.forEach { write(it) }
            writeShort(methods.size); methods.forEach { write(it) }
            if (innerName >= 0) {
                writeShort(1)
                writeShort(innerName)
                writeInt(2 + innerClasses.size * 8)
                writeShort(innerClasses.size)
                innerClasses.forEach { e -> e.forEach { writeShort(it) } }
            } else writeShort(0)
        }
        return out.toByteArray()
    }
}
