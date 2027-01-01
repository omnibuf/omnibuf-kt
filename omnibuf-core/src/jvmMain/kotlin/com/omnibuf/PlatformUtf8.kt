package com.omnibuf

import java.lang.invoke.MethodHandles
import java.lang.invoke.VarHandle
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.CharBuffer
import java.nio.charset.CharsetEncoder
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

private val INT_LE: VarHandle =
    MethodHandles.byteArrayViewVarHandle(IntArray::class.java, ByteOrder.LITTLE_ENDIAN)
private val LONG_LE: VarHandle =
    MethodHandles.byteArrayViewVarHandle(LongArray::class.java, ByteOrder.LITTLE_ENDIAN)

internal actual fun platformGetIntLE(buf: ByteArray, pos: Int): Int =
    INT_LE.get(buf, pos) as Int

internal actual fun platformSetIntLE(buf: ByteArray, pos: Int, v: Int) {
    INT_LE.set(buf, pos, v)
}

internal actual fun platformGetLongLE(buf: ByteArray, pos: Int): Long =
    LONG_LE.get(buf, pos) as Long

internal actual fun platformSetLongLE(buf: ByteArray, pos: Int, v: Long) {
    LONG_LE.set(buf, pos, v)
}

internal actual fun platformEncodeUtf8Strict(s: String): ByteArray {
    val utf8 = s.toByteArray(StandardCharsets.UTF_8)
    // Fast SWAR check for '?' (0x3F) in 8-byte chunks; only scan UTF-16 surrogates if '?' appears.
    val len = utf8.size
    var i = 0
    val limit8 = len - 7
    val mask3f = 0x3F3F_3F3F_3F3F_3F3FL
    val lo01 = 0x0101_0101_0101_0101L
    val hi80 = -0x7F7F_7F7F_7F7F_7F80L // 0x8080_8080_8080_8080UL
    while (i < limit8) {
        val word = (LONG_LE.get(utf8, i) as Long) xor mask3f
        if (((word - lo01) and word.inv() and hi80) != 0L) {
            checkNoUnpairedSurrogates(s)
            return utf8
        }
        i += 8
    }
    while (i < len) {
        if (utf8[i] == 0x3F.toByte()) {
            checkNoUnpairedSurrogates(s)
            break
        }
        i++
    }
    return utf8
}

private class Utf8Scratch {
    val chars: CharArray = CharArray(4096)
    val charBuf: CharBuffer = CharBuffer.wrap(chars)
    val encoder: CharsetEncoder = StandardCharsets.UTF_8.newEncoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
}

private val UTF8_SCRATCH_POOL: ThreadLocal<Utf8Scratch> = ThreadLocal.withInitial { Utf8Scratch() }

/**
 * Encodes [s] as strict UTF-8 directly into `dst[dstPos..]` when `dst.size - dstPos >= s.length * 3`
 * using a pooled `char[]` chunk buffer so OpenJDK's SIMD `CharsetEncoder.encodeArrayLoop` runs
 * with zero temporary `ByteArray` allocations. Returns the number of UTF-8 bytes written.
 */
internal actual fun platformEncodeUtf8Into(s: String, dst: ByteArray, dstPos: Int): Int {
    val scratch = UTF8_SCRATCH_POOL.get()
    val enc = scratch.encoder
    enc.reset()
    val chars = scratch.chars
    val cb = scratch.charBuf
    val bb = ByteBuffer.wrap(dst, dstPos, dst.size - dstPos)
    val n = s.length
    var srcOff = 0
    while (srcOff < n) {
        var chunk = minOf(chars.size, n - srcOff)
        var srcEnd = srcOff + chunk
        if (srcEnd < n && s[srcEnd - 1].isHighSurrogate()) {
            if (s[srcEnd].isLowSurrogate()) {
                chunk--
                srcEnd--
            } else {
                throw OmniBufException("omnibuf: unpaired UTF-16 surrogate in WireString")
            }
        }
        s.toCharArray(chars, 0, srcOff, srcEnd)
        cb.position(0).limit(chunk)
        val cr = enc.encode(cb, bb, srcEnd == n)
        if (!cr.isUnderflow || cb.hasRemaining()) {
            throw OmniBufException("omnibuf: unpaired UTF-16 surrogate in WireString")
        }
        srcOff = srcEnd
    }
    val fr = enc.flush(bb)
    if (!fr.isUnderflow) {
        throw OmniBufException("omnibuf: unpaired UTF-16 surrogate in WireString")
    }
    return bb.position() - dstPos
}

internal actual fun platformWriteStringDirect(dst: ByteArray, pos: Int, s: String): Int {
    val utf8 = s.toByteArray(StandardCharsets.UTF_8)
    val len = utf8.size
    var p = pos
    if (len <= 127) {
        dst[p++] = ((len shl 1) or 1).toByte()
    } else {
        p = PrefixVarint.writeUint32(dst, p, len)
    }
    val mask3f = 0x3F3F_3F3F_3F3F_3F3FL
    val lo01 = 0x0101_0101_0101_0101L
    val hi80 = -0x7F7F_7F7F_7F7F_7F80L
    if (len >= 8) {
        if (len <= 16) {
            val w0 = LONG_LE.get(utf8, 0) as Long
            val w1 = LONG_LE.get(utf8, len - 8) as Long
            LONG_LE.set(dst, p, w0)
            LONG_LE.set(dst, p + len - 8, w1)
            val x0 = w0 xor mask3f
            val x1 = w1 xor mask3f
            if (((((x0 - lo01) and x0.inv()) or ((x1 - lo01) and x1.inv())) and hi80) != 0L) {
                checkNoUnpairedSurrogates(s)
            }
            return p + len
        }
        var hit = 0L
        var i = 0
        val last16 = len - 16
        while (i <= last16) {
            val w0 = LONG_LE.get(utf8, i) as Long
            val w1 = LONG_LE.get(utf8, i + 8) as Long
            LONG_LE.set(dst, p + i, w0)
            LONG_LE.set(dst, p + i + 8, w1)
            val x0 = w0 xor mask3f
            val x1 = w1 xor mask3f
            hit = hit or (((x0 - lo01) and x0.inv()) or ((x1 - lo01) and x1.inv()))
            i += 16
        }
        val last = len - 8
        if (i < last) {
            val w = LONG_LE.get(utf8, i) as Long
            LONG_LE.set(dst, p + i, w)
            val x = w xor mask3f
            hit = hit or ((x - lo01) and x.inv())
        }
        if (i < len) {
            val w = LONG_LE.get(utf8, last) as Long
            LONG_LE.set(dst, p + last, w)
            val x = w xor mask3f
            hit = hit or ((x - lo01) and x.inv())
        }
        if ((hit and hi80) != 0L) {
            checkNoUnpairedSurrogates(s)
        }
        return p + len
    }
    if (len >= 4) {
        val w0 = INT_LE.get(utf8, 0) as Int
        val w1 = INT_LE.get(utf8, len - 4) as Int
        INT_LE.set(dst, p, w0)
        INT_LE.set(dst, p + len - 4, w1)
        val x0 = w0 xor 0x3F3F_3F3F
        val x1 = w1 xor 0x3F3F_3F3F
        if (((((x0 - 0x0101_0101) and x0.inv()) or ((x1 - 0x0101_0101) and x1.inv())) and -0x7F7F_7F80) != 0) {
            checkNoUnpairedSurrogates(s)
        }
        return p + len
    }
    var found = 0
    for (i in 0 until len) {
        val b = utf8[i]
        dst[p + i] = b
        if (b == 0x3F.toByte()) found = 1
    }
    if (found != 0) {
        checkNoUnpairedSurrogates(s)
    }
    return p + len
}

internal actual fun platformDecodeAscii(buf: ByteArray, off: Int, len: Int): String =
    String(buf, off, len, StandardCharsets.ISO_8859_1)

private val ENCODER_POOL: ThreadLocal<WireEncoder> = ThreadLocal.withInitial { WireEncoder(1024) }

internal actual fun platformAcquireEncoder(): WireEncoder {
    val enc = ENCODER_POOL.get()
    if (enc.capacity > 1024 * 1024) {
        val fresh = WireEncoder(1024)
        ENCODER_POOL.set(fresh)
        return fresh
    }
    enc.reset()
    return enc
}

private fun checkNoUnpairedSurrogates(s: String) {
    val n = s.length
    var i = 0
    while (i < n) {
        val c = s[i]
        if (c.isSurrogate()) {
            if (c.isHighSurrogate() && i + 1 < n && s[i + 1].isLowSurrogate()) {
                i++
            } else {
                throw OmniBufException("omnibuf: unpaired UTF-16 surrogate in WireString")
            }
        }
        i++
    }
}
