package com.mobilenative.buildengine.core.util

import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/**
 * Streaming decoder for the classic `.lzma` ("LZMA alone") format, as written by
 * `xz --format=lzma` or Python's `lzma.compress(data, format=lzma.FORMAT_ALONE)`.
 *
 * The toolchain archives use it because LZMA compresses the (stored) compiler jars about
 * 2.5x better than gzip, and Android has no built-in LZMA/XZ decoder. Integrity is not this
 * class's job: the installer verifies the SHA-256 of the whole archive.
 *
 * Header: 1 byte properties (lc/lp/pb), 4 bytes dictionary size (LE), 8 bytes uncompressed
 * size (LE, -1 = unknown, stream ends with an end marker). Memory use is one dictionary-sized
 * window (capped at [maxDictSize]) plus ~30 KB of probability tables.
 */
class LzmaInputStream(
    private val input: InputStream,
    maxDictSize: Int = 64 shl 20,
) : InputStream() {
    // ---- input buffering (the range decoder reads byte by byte)
    private val inBuf = ByteArray(IO_BUFFER)
    private var inPos = 0
    private var inLen = 0

    private fun nextByte(): Int {
        if (inPos == inLen) {
            inLen = input.read(inBuf, 0, inBuf.size)
            inPos = 0
            if (inLen <= 0) { inLen = 0; throw EOFException("Truncated LZMA stream") }
        }
        return inBuf[inPos++].toInt() and 0xff
    }

    // ---- header
    private val lc: Int
    private val lp: Int
    private val pb: Int
    private val dictSize: Int
    private val expectedSize: Long // -1 = unknown (end marker)

    // ---- output window
    private val window: ByteArray
    private var wPos = 0
    private var produced = 0L
    private var pending = 0 // bytes in the window not yet returned by read()
    private var finished = false

    // ---- range decoder
    private var range = -1 // 0xFFFFFFFF
    private var code = 0

    // ---- LZMA state
    private var state = 0
    private var rep0 = 0
    private var rep1 = 0
    private var rep2 = 0
    private var rep3 = 0
    private var matchRemaining = 0 // bytes of the current match not yet copied into the window

    private val isMatch: ShortArray
    private val isRep = prob(STATES)
    private val isRepG0 = prob(STATES)
    private val isRepG1 = prob(STATES)
    private val isRepG2 = prob(STATES)
    private val isRep0Long: ShortArray
    private val posSlot = prob(LEN_TO_POS_STATES shl 6)
    private val posDecoders = prob(FULL_DISTANCES - END_POS_MODEL_INDEX)
    private val align = prob(1 shl ALIGN_BITS)
    private val literal: ShortArray
    private val lenDecoder: LenDecoder
    private val repLenDecoder: LenDecoder

    init {
        val header = ByteArray(13)
        var off = 0
        while (off < 13) {
            val n = input.read(header, off, 13 - off)
            if (n < 0) throw EOFException("Truncated LZMA header")
            off += n
        }
        var props = header[0].toInt() and 0xff
        if (props >= 9 * 5 * 5) throw IOException("Invalid LZMA properties byte $props")
        lc = props % 9; props /= 9
        lp = props % 5
        pb = props / 5
        val dict = (header[1].toLong() and 0xff) or ((header[2].toLong() and 0xff) shl 8) or
            ((header[3].toLong() and 0xff) shl 16) or ((header[4].toLong() and 0xff) shl 24)
        var size = 0L
        for (i in 0 until 8) size = size or ((header[5 + i].toLong() and 0xff) shl (8 * i))
        expectedSize = size
        if (dict > maxDictSize) throw IOException("LZMA dictionary of $dict bytes exceeds the limit of $maxDictSize")
        dictSize = maxOf(dict.toInt(), 4096)
        // A window larger than the whole output is pointless.
        val windowSize = if (expectedSize in 0 until dictSize.toLong()) maxOf(expectedSize.toInt(), 4096) else dictSize
        window = ByteArray(windowSize)

        val posStates = 1 shl pb
        isMatch = prob(STATES shl POS_STATES_BITS_MAX)
        isRep0Long = prob(STATES shl POS_STATES_BITS_MAX)
        literal = prob(0x300 shl (lc + lp))
        lenDecoder = LenDecoder(posStates)
        repLenDecoder = LenDecoder(posStates)

        if (nextByte() != 0) throw IOException("Corrupt LZMA stream (bad range coder start)")
        repeat(4) { code = (code shl 8) or nextByte() }
        if (code == range) throw IOException("Corrupt LZMA stream")
        if (expectedSize == 0L) finished = true
    }

    // ------------------------------------------------------------------ InputStream
    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        var done = 0
        while (done < len) {
            if (pending == 0) {
                if (finished) break
                decodeMore()
                if (pending == 0) break
            }
            // pending bytes end at wPos (circular)
            var start = wPos - pending
            if (start < 0) start += window.size
            val chunk = minOf(len - done, pending, window.size - start)
            System.arraycopy(window, start, b, off + done, chunk)
            pending -= chunk
            done += chunk
        }
        return if (done == 0 && finished && pending == 0) -1 else done
    }

    override fun available(): Int = pending

    override fun close() = input.close()

    // ------------------------------------------------------------------ decoding
    private fun putByte(v: Int) {
        window[wPos] = v.toByte()
        if (++wPos == window.size) wPos = 0
        produced++
        pending++
    }

    private fun byteAt(distance: Int): Int { // distance 0 = last byte written
        var i = wPos - distance - 1
        if (i < 0) i += window.size
        return window[i].toInt() and 0xff
    }

    /** Copies (part of) the current match; keeps pending below the window size. */
    private fun copyMatch() {
        val room = window.size - pending
        var n = minOf(matchRemaining, room, MAX_MATCH_LEN)
        if (expectedSize >= 0) n = minOf(n.toLong(), expectedSize - produced).toInt()
        val dist = rep0
        matchRemaining -= n
        while (n-- > 0) putByte(byteAt(dist))
        if (expectedSize >= 0 && produced >= expectedSize) { finished = true; matchRemaining = 0 }
    }

    /** Decodes at least one symbol (or the remainder of a long match). */
    private fun decodeMore() {
        if (matchRemaining > 0) { copyMatch(); return }
        if (expectedSize >= 0 && produced >= expectedSize) { finished = true; return }
        // Stop well before the window could overwrite unread bytes.
        var budget = 0
        while (!finished && matchRemaining == 0 && pending < window.size - MAX_MATCH_LEN - 1 && budget < 4096) {
            decodeSymbol()
            budget++
            if (expectedSize >= 0 && produced >= expectedSize) finished = true
        }
    }

    private fun decodeSymbol() {
        val posState = produced.toInt() and ((1 shl pb) - 1)
        if (bit(isMatch, (state shl POS_STATES_BITS_MAX) + posState) == 0) {
            decodeLiteral()
            state = if (state < 4) 0 else if (state < 10) state - 3 else state - 6
            return
        }
        val len: Int
        if (bit(isRep, state) == 0) {
            rep3 = rep2; rep2 = rep1; rep1 = rep0
            len = lenDecoder.decode(posState)
            state = if (state < 7) 7 else 10
            rep0 = decodeDistance(len)
            if (rep0 == -1) { // end marker
                if (expectedSize >= 0 && produced != expectedSize) throw IOException("LZMA end marker before the declared size")
                finished = true
                return
            }
        } else {
            if (bit(isRepG0, state) == 0) {
                if (bit(isRep0Long, (state shl POS_STATES_BITS_MAX) + posState) == 0) { // short rep
                    checkDistance(rep0)
                    state = if (state < 7) 9 else 11
                    putByte(byteAt(rep0))
                    return
                }
            } else {
                val dist: Int
                if (bit(isRepG1, state) == 0) {
                    dist = rep1
                } else {
                    if (bit(isRepG2, state) == 0) {
                        dist = rep2
                    } else {
                        dist = rep3; rep3 = rep2
                    }
                    rep2 = rep1
                }
                rep1 = rep0; rep0 = dist
            }
            len = repLenDecoder.decode(posState)
            state = if (state < 7) 8 else 11
        }
        checkDistance(rep0)
        matchRemaining = len
        copyMatch()
    }

    private fun checkDistance(d: Int) {
        val dist = d.toLong() and 0xffffffffL
        if (dist >= produced || dist >= dictSize || dist >= window.size) throw IOException("Corrupt LZMA stream (distance $dist)")
    }

    private fun decodeLiteral() {
        val prev = if (produced == 0L) 0 else byteAt(0)
        val lpMask = (1 shl lp) - 1
        val base = 0x300 * ((((produced.toInt() and lpMask) shl lc) + (prev ushr (8 - lc))))
        var sym = 1
        if (state >= 7) {
            checkDistance(rep0)
            var matchByte = byteAt(rep0)
            while (sym < 0x100) {
                val matchBit = (matchByte ushr 7) and 1
                matchByte = matchByte shl 1
                val b = bit(literal, base + ((1 + matchBit) shl 8) + sym)
                sym = (sym shl 1) or b
                if (matchBit != b) break
            }
        }
        while (sym < 0x100) sym = (sym shl 1) or bit(literal, base + sym)
        putByte(sym and 0xff)
    }

    private fun decodeDistance(len: Int): Int {
        val lenState = minOf(len - MATCH_MIN_LEN, LEN_TO_POS_STATES - 1)
        val slot = bitTree(posSlot, lenState shl 6, 6)
        if (slot < START_POS_MODEL_INDEX) return slot
        val directBits = (slot ushr 1) - 1
        var dist = (2 or (slot and 1)) shl directBits
        if (slot < END_POS_MODEL_INDEX) {
            dist += reverseBitTree(posDecoders, dist - slot - 1, directBits)
        } else {
            dist += directBits(directBits - ALIGN_BITS) shl ALIGN_BITS
            dist += reverseBitTree(align, 0, ALIGN_BITS)
        }
        return dist
    }

    // ------------------------------------------------------------------ range coder
    private fun normalize() {
        if ((range ushr 24) == 0) {
            range = range shl 8
            code = (code shl 8) or nextByte()
        }
    }

    private fun bit(probs: ShortArray, i: Int): Int {
        val p = probs[i].toInt()
        val bound = (range ushr BIT_MODEL_TOTAL_BITS) * p
        return if ((code xor Int.MIN_VALUE) < (bound xor Int.MIN_VALUE)) { // unsigned code < bound
            range = bound
            probs[i] = (p + ((BIT_MODEL_TOTAL - p) ushr MOVE_BITS)).toShort()
            normalize()
            0
        } else {
            range -= bound
            code -= bound
            probs[i] = (p - (p ushr MOVE_BITS)).toShort()
            normalize()
            1
        }
    }

    private fun directBits(count: Int): Int {
        var result = 0
        repeat(count) {
            range = range ushr 1
            val t = (code - range) ushr 31 // 1 if code < range (unsigned, code < 2*range holds)
            code -= range and (t - 1)
            result = (result shl 1) or (1 - t)
            normalize()
        }
        return result
    }

    private fun bitTree(probs: ShortArray, base: Int, bits: Int): Int {
        var m = 1
        repeat(bits) { m = (m shl 1) or bit(probs, base + m) }
        return m - (1 shl bits)
    }

    private fun reverseBitTree(probs: ShortArray, base: Int, bits: Int): Int {
        var m = 1
        var sym = 0
        for (i in 0 until bits) {
            val b = bit(probs, base + m)
            m = (m shl 1) or b
            sym = sym or (b shl i)
        }
        return sym
    }

    private inner class LenDecoder(posStates: Int) {
        private val choice = prob(2)
        private val low = prob(posStates shl LEN_LOW_BITS)
        private val mid = prob(posStates shl LEN_MID_BITS)
        private val high = prob(1 shl LEN_HIGH_BITS)

        fun decode(posState: Int): Int = MATCH_MIN_LEN + when {
            bit(choice, 0) == 0 -> bitTree(low, posState shl LEN_LOW_BITS, LEN_LOW_BITS)
            bit(choice, 1) == 0 -> (1 shl LEN_LOW_BITS) + bitTree(mid, posState shl LEN_MID_BITS, LEN_MID_BITS)
            else -> (1 shl LEN_LOW_BITS) + (1 shl LEN_MID_BITS) + bitTree(high, 0, LEN_HIGH_BITS)
        }
    }

    private companion object {
        const val STATES = 12
        const val POS_STATES_BITS_MAX = 4
        const val LEN_TO_POS_STATES = 4
        const val START_POS_MODEL_INDEX = 4
        const val END_POS_MODEL_INDEX = 14
        const val FULL_DISTANCES = 1 shl (END_POS_MODEL_INDEX / 2)
        const val ALIGN_BITS = 4
        const val MATCH_MIN_LEN = 2
        const val MAX_MATCH_LEN = 273
        const val LEN_LOW_BITS = 3
        const val LEN_MID_BITS = 3
        const val LEN_HIGH_BITS = 8
        const val BIT_MODEL_TOTAL_BITS = 11
        const val BIT_MODEL_TOTAL = 1 shl BIT_MODEL_TOTAL_BITS
        const val MOVE_BITS = 5

        fun prob(n: Int) = ShortArray(n) { (BIT_MODEL_TOTAL / 2).toShort() }
    }
}
