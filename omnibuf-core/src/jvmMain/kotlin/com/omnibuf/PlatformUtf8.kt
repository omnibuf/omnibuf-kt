package com.omnibuf

import java.lang.invoke.MethodHandles
import java.lang.invoke.VarHandle
import java.nio.ByteOrder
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

internal actual fun platformDecodeAscii(buf: ByteArray, off: Int, len: Int): String =
    String(buf, off, len, StandardCharsets.ISO_8859_1)

private val ENCODER_POOL: ThreadLocal<WireEncoder> = ThreadLocal.withInitial { WireEncoder(512) }

internal actual fun platformAcquireEncoder(): WireEncoder {
    val enc = ENCODER_POOL.get()
    if (enc.capacity > 1024 * 1024) {
        val fresh = WireEncoder(512)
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
