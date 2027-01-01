package com.omnibuf

/**
 * Pure Kotlin Multiplatform Prefix-Varint (TZCNT) and ZigZag codec with little-endian helpers.
 *
 * Leading-byte width dispatch via [Int.countTrailingZeroBits]:
 * - `tz == 0` (`(b0 & 1) != 0`): 1 byte, 7 payload bits (`0..127`)
 * - `tz == 1` (`(b0 & 2) != 0`): 2 bytes LE, 14 payload bits (`0..16,383`)
 * - `tz == 2` (`(b0 & 4) != 0`): 4 bytes LE, 29 payload bits (`0..536,870,911`)
 * - `b0 == 0` (`tz == 32`): 9 bytes (`0x00` + 8-byte LE uint64)
 * - `(b0 & 0x07) == 0 && b0 != 0` (`tz` in `3..7`): reserved marker, rejected
 */
public object PrefixVarint {
    public const val MAX_1BYTE: Long = 127L
    public const val MAX_2BYTE: Long = 16_383L
    public const val MAX_4BYTE: Long = 536_870_911L

    public data class Decoded(
        val value: Long,
        val bytesRead: Int,
    )

    public fun getShortLE(buf: ByteArray, pos: Int): Short =
        ((buf[pos].toInt() and 0xFF) or ((buf[pos + 1].toInt() and 0xFF) shl 8)).toShort()

    public fun getUShortLE(buf: ByteArray, pos: Int): Int =
        (buf[pos].toInt() and 0xFF) or ((buf[pos + 1].toInt() and 0xFF) shl 8)

    public fun setShortLE(buf: ByteArray, pos: Int, v: Short) {
        val iv = v.toInt()
        buf[pos] = iv.toByte()
        buf[pos + 1] = (iv ushr 8).toByte()
    }

    public fun getIntLE(buf: ByteArray, pos: Int): Int =
        (buf[pos].toInt() and 0xFF) or
            ((buf[pos + 1].toInt() and 0xFF) shl 8) or
            ((buf[pos + 2].toInt() and 0xFF) shl 16) or
            ((buf[pos + 3].toInt() and 0xFF) shl 24)

    public fun setIntLE(buf: ByteArray, pos: Int, v: Int) {
        buf[pos] = v.toByte()
        buf[pos + 1] = (v ushr 8).toByte()
        buf[pos + 2] = (v ushr 16).toByte()
        buf[pos + 3] = (v ushr 24).toByte()
    }

    public fun getLongLE(buf: ByteArray, pos: Int): Long =
        (buf[pos].toLong() and 0xFFL) or
            ((buf[pos + 1].toLong() and 0xFFL) shl 8) or
            ((buf[pos + 2].toLong() and 0xFFL) shl 16) or
            ((buf[pos + 3].toLong() and 0xFFL) shl 24) or
            ((buf[pos + 4].toLong() and 0xFFL) shl 32) or
            ((buf[pos + 5].toLong() and 0xFFL) shl 40) or
            ((buf[pos + 6].toLong() and 0xFFL) shl 48) or
            ((buf[pos + 7].toLong() and 0xFFL) shl 56)

    public fun setLongLE(buf: ByteArray, pos: Int, v: Long) {
        buf[pos] = v.toByte()
        buf[pos + 1] = (v ushr 8).toByte()
        buf[pos + 2] = (v ushr 16).toByte()
        buf[pos + 3] = (v ushr 24).toByte()
        buf[pos + 4] = (v ushr 32).toByte()
        buf[pos + 5] = (v ushr 40).toByte()
        buf[pos + 6] = (v ushr 48).toByte()
        buf[pos + 7] = (v ushr 56).toByte()
    }

    public fun encodedLength(v: Long): Int =
        when {
            (v and MAX_1BYTE.inv()) == 0L -> 1
            (v and MAX_2BYTE.inv()) == 0L -> 2
            (v and MAX_4BYTE.inv()) == 0L -> 4
            else -> 9
        }

    public fun encodedLength32(v: Int): Int =
        when {
            (v and 0x7F.inv()) == 0 -> 1
            (v and 0x3FFF.inv()) == 0 -> 2
            (v and 0x1FFF_FFFF.inv()) == 0 -> 4
            else -> 9
        }

    public fun write(dst: ByteArray, pos: Int, v: Long): Int {
        if ((v and MAX_1BYTE.inv()) == 0L) {
            dst[pos] = ((v shl 1) or 1L).toByte()
            return pos + 1
        }
        if ((v and MAX_2BYTE.inv()) == 0L) {
            val enc = ((v shl 2) or 2L).toInt()
            dst[pos] = enc.toByte()
            dst[pos + 1] = (enc ushr 8).toByte()
            return pos + 2
        }
        if ((v and MAX_4BYTE.inv()) == 0L) {
            setIntLE(dst, pos, ((v shl 3) or 4L).toInt())
            return pos + 4
        }
        dst[pos] = 0
        setLongLE(dst, pos + 1, v)
        return pos + 9
    }

    public fun writeUint32(dst: ByteArray, pos: Int, v: Int): Int {
        if ((v and 0x7F.inv()) == 0) {
            dst[pos] = ((v shl 1) or 1).toByte()
            return pos + 1
        }
        if ((v and 0x3FFF.inv()) == 0) {
            val enc = (v shl 2) or 2
            dst[pos] = enc.toByte()
            dst[pos + 1] = (enc ushr 8).toByte()
            return pos + 2
        }
        if ((v and 0x1FFF_FFFF.inv()) == 0) {
            setIntLE(dst, pos, (v shl 3) or 4)
            return pos + 4
        }
        dst[pos] = 0
        setLongLE(dst, pos + 1, v.toLong() and 0xFFFF_FFFFL)
        return pos + 9
    }

    public fun writeOverlong2Byte(dst: ByteArray, pos: Int, v: Int) {
        val enc = (v shl 2) or 2
        dst[pos] = enc.toByte()
        dst[pos + 1] = (enc ushr 8).toByte()
    }

    public fun widthFromLeadingByte(b0: Int): Int {
        val unsigned = b0 and 0xFF
        return when (unsigned.countTrailingZeroBits()) {
            0 -> 1
            1 -> 2
            2 -> 4
            32 -> 9
            else -> throw OmniBufException(
                "omnibuf: reserved prefix-varint marker 0x${unsigned.toString(16).padStart(2, '0')}"
            )
        }
    }

    public fun decode(src: ByteArray, pos: Int, limit: Int): Decoded {
        if (pos >= limit) {
            throw OmniBufException("omnibuf: unexpected EOF reading prefix-varint")
        }
        val b0 = src[pos].toInt() and 0xFF
        return when (b0.countTrailingZeroBits()) {
            0 -> Decoded((b0 ushr 1).toLong(), 1)
            1 -> {
                if (limit - pos < 2) {
                    throw OmniBufException("omnibuf: truncated 2-byte prefix-varint")
                }
                Decoded((getUShortLE(src, pos) ushr 2).toLong(), 2)
            }
            2 -> {
                if (limit - pos < 4) {
                    throw OmniBufException("omnibuf: truncated 4-byte prefix-varint")
                }
                val u32 = getIntLE(src, pos).toLong() and 0xFFFF_FFFFL
                Decoded(u32 ushr 3, 4)
            }
            32 -> {
                if (limit - pos < 9) {
                    throw OmniBufException("omnibuf: truncated 9-byte prefix-varint")
                }
                Decoded(getLongLE(src, pos + 1), 9)
            }
            else -> throw OmniBufException(
                "omnibuf: reserved prefix-varint marker 0x${b0.toString(16).padStart(2, '0')}"
            )
        }
    }

    public fun skipVarint(src: ByteArray, pos: Int, limit: Int): Int {
        if (pos >= limit) return -1
        val b0 = src[pos].toInt() and 0xFF
        return when (b0.countTrailingZeroBits()) {
            0 -> pos + 1
            1 -> if (limit - pos >= 2) pos + 2 else -1
            2 -> if (limit - pos >= 4) pos + 4 else -1
            32 -> if (limit - pos >= 9) pos + 9 else -1
            else -> -1
        }
    }

    public fun decodeValueOrZero(src: ByteArray, pos: Int, limit: Int): Long {
        if (pos >= limit) return 0L
        val b0 = src[pos].toInt() and 0xFF
        return when (b0.countTrailingZeroBits()) {
            0 -> (b0 ushr 1).toLong()
            1 -> if (limit - pos >= 2) (getUShortLE(src, pos) ushr 2).toLong() else 0L
            2 -> if (limit - pos >= 4) ((getIntLE(src, pos).toLong() and 0xFFFF_FFFFL) ushr 3) else 0L
            32 -> if (limit - pos >= 9) getLongLE(src, pos + 1) else 0L
            else -> 0L
        }
    }

    /**
     * Zero-allocation length-prefixed slice probe returning packed `(bodyStart << 32) | bodyEnd`,
     * or `-1L` on framing/bounds error.
     */
    public fun tryReadLengthSlicePacked(src: ByteArray, pos: Int, limit: Int, minLen: Int): Long {
        if (pos >= limit) return -1L
        val b0 = src[pos].toInt() and 0xFF
        val byteLen: ULong
        val bodyStart: Int
        when (b0.countTrailingZeroBits()) {
            0 -> {
                byteLen = (b0 ushr 1).toULong()
                bodyStart = pos + 1
            }
            1 -> {
                if (limit - pos < 2) return -1L
                byteLen = (getUShortLE(src, pos) ushr 2).toULong()
                bodyStart = pos + 2
            }
            2 -> {
                if (limit - pos < 4) return -1L
                byteLen = ((getIntLE(src, pos).toLong() and 0xFFFF_FFFFL) ushr 3).toULong()
                bodyStart = pos + 4
            }
            32 -> {
                if (limit - pos < 9) return -1L
                byteLen = getLongLE(src, pos + 1).toULong()
                bodyStart = pos + 9
            }
            else -> return -1L
        }
        val rem = (limit - bodyStart).toULong()
        if (byteLen < minLen.toULong() || byteLen > rem) {
            return -1L
        }
        val bodyEnd = bodyStart + byteLen.toInt()
        return (bodyStart.toLong() shl 32) or (bodyEnd.toLong() and 0xFFFF_FFFFL)
    }

    public fun readLengthSlicePacked(src: ByteArray, pos: Int, limit: Int, minLen: Int): Long {
        val packed = tryReadLengthSlicePacked(src, pos, limit, minLen)
        if (packed < 0L) {
            val d = decode(src, pos, limit)
            throw OmniBufException("omnibuf: length-prefixed payload (${d.value.toULong()}) out of bounds at $pos")
        }
        return packed
    }

    public fun encodeZigZag64(n: Long): Long = (n shl 1) xor (n shr 63)

    public fun encodeZigZag32(n: Int): Long {
        val wide = n.toLong()
        return (wide shl 1) xor (wide shr 63)
    }

    public fun decodeZigZag64(u: Long): Long = (u ushr 1) xor -(u and 1L)

    public fun decodeZigZag32(u: Long): Int = ((u ushr 1) xor -(u and 1L)).toInt()
}
