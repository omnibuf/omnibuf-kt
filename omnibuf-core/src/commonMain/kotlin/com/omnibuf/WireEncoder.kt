package com.omnibuf

/**
 * Single-pass binary encoder for OmniBuf v1 packets with 2-byte optimistic container
 * backpatching, strict nesting depth enforcement, and deterministic map key ordering.
 */
public class WireEncoder {
    private var buf: ByteArray
    private var pos: Int = 0

    private var lenStack: IntArray? = null
    private var stackDepth: Int = 0
    private var depth: Int = 0

    public constructor(initialCapacity: Int = 256) {
        if (initialCapacity < 0 || initialCapacity > MAX_ARRAY_SIZE) {
            throw OmniBufException("omnibuf: invalid initial encoder capacity: $initialCapacity")
        }
        this.buf = ByteArray(maxOf(32, initialCapacity))
    }

    /**
     * Wraps an existing destination buffer starting at [initialPos] (preserving
     * `existingBuf[0 until initialPos]` as an existing prefix).
     */
    public constructor(existingBuf: ByteArray, initialPos: Int) {
        if (initialPos < 0 || initialPos > existingBuf.size) {
            throw OmniBufException("omnibuf: invalid existing buffer or initialPos")
        }
        this.buf = existingBuf
        this.pos = initialPos
    }

    public val size: Int get() = pos
    public val capacity: Int get() = buf.size

    public fun reset() {
        pos = 0
        stackDepth = 0
        depth = 0
    }

    /**
     * If this encoder shares the same backing array as [raw] and future writes could
     * overlap `raw[rawOffset until rawOffset + rawLength]`, detaches onto a fresh array
     * while preserving `buf[0 until pos]`.
     */
    public fun detachIfAliased(raw: ByteArray, rawOffset: Int, rawLength: Int) {
        if (rawOffset < 0 || rawLength < 0 || rawLength > raw.size - rawOffset) {
            throw OmniBufException("omnibuf: raw slice out of bounds")
        }
        if (buf === raw && rawLength > 0) {
            val dstEnd = buf.size.toLong()
            val rawEnd = rawOffset.toLong() + rawLength.toLong()
            if (rawEnd > 0L && rawOffset.toLong() < dstEnd) {
                val nextCap = maxOf(pos.toLong() + rawLength.toLong() + 64L, 64L)
                if (nextCap > MAX_ARRAY_SIZE) {
                    throw OmniBufException("omnibuf: aliased splice exceeds maximum array size")
                }
                buf = buf.copyOf(nextCap.toInt())
            }
        }
    }

    public fun toByteArray(): ByteArray {
        if (depth != 0 || stackDepth != 0) {
            throw OmniBufException("omnibuf: unclosed container on encoder (depth=$depth)")
        }
        return buf.copyOf(pos)
    }

    private fun ensureCapacity(additional: Int) {
        if (additional < 0) {
            throw OmniBufException("omnibuf: negative capacity request: $additional")
        }
        if (buf.size - pos < additional) {
            growBuffer(pos.toLong() + additional.toLong())
        }
    }

    private fun ensureCapacityLong(totalNeeded: Long) {
        if (totalNeeded < 0L || totalNeeded > buf.size.toLong()) {
            growBuffer(totalNeeded)
        }
    }

    private fun growBuffer(totalNeeded: Long) {
        if (totalNeeded < 0L || totalNeeded > MAX_ARRAY_SIZE) {
            throw OmniBufException("omnibuf: packet exceeds maximum array size")
        }
        val needed = totalNeeded.toInt()
        var newCap = maxOf(buf.size, 32).toLong()
        while (newCap < needed) {
            newCap = minOf(newCap shl 1, MAX_ARRAY_SIZE.toLong())
            if (newCap < needed && newCap == MAX_ARRAY_SIZE.toLong()) break
        }
        buf = buf.copyOf(newCap.toInt())
    }

    private fun pushContainer(token: Int) {
        var s = lenStack
        if (s == null) {
            s = IntArray(16)
            lenStack = s
        } else if (stackDepth == s.size) {
            s = s.copyOf(s.size shl 1)
            lenStack = s
        }
        s[stackDepth++] = token
    }

    public fun writeRawBytes(raw: ByteArray, off: Int = 0, len: Int = raw.size - off) {
        if (off < 0 || len < 0 || len > raw.size - off) {
            throw OmniBufException("omnibuf: raw byte slice out of bounds")
        }
        if (len == 0) return
        ensureCapacity(len)
        raw.copyInto(buf, pos, off, off + len)
        pos += len
    }

    public fun writeRawByte(b: Int) {
        ensureCapacity(1)
        buf[pos++] = b.toByte()
    }

    public fun writeInlineFixed32(v: Int) {
        ensureCapacity(4)
        PrefixVarint.setIntLE(buf, pos, v)
        pos += 4
    }

    public fun writeInlineFixed64(v: Long) {
        ensureCapacity(8)
        PrefixVarint.setLongLE(buf, pos, v)
        pos += 8
    }

    public fun writeVarint(v: Long) {
        ensureCapacity(9)
        pos = PrefixVarint.write(buf, pos, v)
    }

    public fun writeTag(fieldNumber: Int, wireType: Int) {
        if (fieldNumber in 1..7 && (wireType and 0x0F.inv()) == 0) {
            ensureCapacity(1)
            buf[pos++] = ((((fieldNumber shl 4) or wireType) shl 1) or 1).toByte()
            return
        }
        val tag = WireType.makeTag(fieldNumber, wireType)
        ensureCapacity(9)
        pos = PrefixVarint.write(buf, pos, tag)
    }

    private fun writeTagUnchecked(fieldNumber: Int, wireType: Int) {
        if (fieldNumber in 1..7) {
            buf[pos++] = ((((fieldNumber shl 4) or wireType) shl 1) or 1).toByte()
        } else if (fieldNumber in 8..1023) {
            PrefixVarint.setShortLE(buf, pos, ((((fieldNumber shl 4) or wireType) shl 2) or 2).toShort())
            pos += 2
        } else {
            pos = PrefixVarint.write(buf, pos, WireType.makeTag(fieldNumber, wireType))
        }
    }

    public fun writeUint(fieldNumber: Int, v: Long) {
        ensureCapacity(18)
        writeTagUnchecked(fieldNumber, WireType.WIRE_UINT)
        pos = PrefixVarint.write(buf, pos, v)
    }

    public fun writeUint1BTag(tag: Byte, v: Long) {
        if (buf.size - pos < 10) growBuffer(pos.toLong() + 10L)
        val dst = buf
        val p = pos
        dst[p] = tag
        pos = PrefixVarint.write(dst, p + 1, v)
    }

    public fun writeUint2BTag(tagLE: Short, v: Long) {
        if (buf.size - pos < 11) growBuffer(pos.toLong() + 11L)
        val dst = buf
        val p = pos
        PrefixVarint.setShortLE(dst, p, tagLE)
        pos = PrefixVarint.write(dst, p + 2, v)
    }

    public fun writeUint32(fieldNumber: Int, v: Int) {
        writeUint(fieldNumber, v.toLong() and 0xFFFF_FFFFL)
    }

    public fun writeUint321BTag(tag: Byte, v: Int) {
        if (buf.size - pos < 10) growBuffer(pos.toLong() + 10L)
        val dst = buf
        val p = pos
        dst[p] = tag
        pos = PrefixVarint.writeUint32(dst, p + 1, v)
    }

    public fun writeUint322BTag(tagLE: Short, v: Int) {
        if (buf.size - pos < 11) growBuffer(pos.toLong() + 11L)
        val dst = buf
        val p = pos
        PrefixVarint.setShortLE(dst, p, tagLE)
        pos = PrefixVarint.writeUint32(dst, p + 2, v)
    }

    public fun writeSint(fieldNumber: Int, v: Long) {
        ensureCapacity(18)
        writeTagUnchecked(fieldNumber, WireType.WIRE_SINT)
        pos = PrefixVarint.write(buf, pos, PrefixVarint.encodeZigZag64(v))
    }

    public fun writeSint1BTag(tag: Byte, v: Long) {
        if (buf.size - pos < 10) growBuffer(pos.toLong() + 10L)
        val dst = buf
        val p = pos
        dst[p] = tag
        pos = PrefixVarint.write(dst, p + 1, PrefixVarint.encodeZigZag64(v))
    }

    public fun writeSint2BTag(tagLE: Short, v: Long) {
        if (buf.size - pos < 11) growBuffer(pos.toLong() + 11L)
        val dst = buf
        val p = pos
        PrefixVarint.setShortLE(dst, p, tagLE)
        pos = PrefixVarint.write(dst, p + 2, PrefixVarint.encodeZigZag64(v))
    }

    public fun writeSint32(fieldNumber: Int, v: Int) {
        ensureCapacity(18)
        writeTagUnchecked(fieldNumber, WireType.WIRE_SINT)
        pos = PrefixVarint.write(buf, pos, PrefixVarint.encodeZigZag32(v))
    }

    public fun writeSint321BTag(tag: Byte, v: Int) {
        if (buf.size - pos < 10) growBuffer(pos.toLong() + 10L)
        val dst = buf
        val p = pos
        dst[p] = tag
        pos = PrefixVarint.write(dst, p + 1, PrefixVarint.encodeZigZag32(v))
    }

    public fun writeSint322BTag(tagLE: Short, v: Int) {
        if (buf.size - pos < 11) growBuffer(pos.toLong() + 11L)
        val dst = buf
        val p = pos
        PrefixVarint.setShortLE(dst, p, tagLE)
        pos = PrefixVarint.write(dst, p + 2, PrefixVarint.encodeZigZag32(v))
    }

    public fun writeBool(fieldNumber: Int, v: Boolean) {
        ensureCapacity(9)
        writeTagUnchecked(fieldNumber, if (v) WireType.WIRE_BOOL_TRUE else WireType.WIRE_BOOL_FALSE)
    }

    public fun writeBool1BTag(tagFalse: Byte, tagTrue: Byte, v: Boolean) {
        if (buf.size - pos < 1) growBuffer(pos.toLong() + 1L)
        buf[pos++] = if (v) tagTrue else tagFalse
    }

    public fun writeBool2BTag(tagFalseLE: Short, tagTrueLE: Short, v: Boolean) {
        if (buf.size - pos < 2) growBuffer(pos.toLong() + 2L)
        PrefixVarint.setShortLE(buf, pos, if (v) tagTrueLE else tagFalseLE)
        pos += 2
    }

    public fun writeFixed32(fieldNumber: Int, v: Int) {
        ensureCapacity(13)
        writeTagUnchecked(fieldNumber, WireType.WIRE_FIXED32)
        PrefixVarint.setIntLE(buf, pos, v)
        pos += 4
    }

    public fun writeFixed321BTag(tag: Byte, v: Int) {
        if (buf.size - pos < 5) growBuffer(pos.toLong() + 5L)
        val dst = buf
        val p = pos
        dst[p] = tag
        PrefixVarint.setIntLE(dst, p + 1, v)
        pos = p + 5
    }

    public fun writeFixed322BTag(tagLE: Short, v: Int) {
        if (buf.size - pos < 6) growBuffer(pos.toLong() + 6L)
        val dst = buf
        val p = pos
        PrefixVarint.setShortLE(dst, p, tagLE)
        PrefixVarint.setIntLE(dst, p + 2, v)
        pos = p + 6
    }

    public fun writeSfixed32(fieldNumber: Int, v: Int) {
        ensureCapacity(13)
        writeTagUnchecked(fieldNumber, WireType.WIRE_SFIXED32)
        PrefixVarint.setIntLE(buf, pos, v)
        pos += 4
    }

    public fun writeFixed64(fieldNumber: Int, v: Long) {
        ensureCapacity(17)
        writeTagUnchecked(fieldNumber, WireType.WIRE_FIXED64)
        PrefixVarint.setLongLE(buf, pos, v)
        pos += 8
    }

    public fun writeFixed641BTag(tag: Byte, v: Long) {
        if (buf.size - pos < 9) growBuffer(pos.toLong() + 9L)
        val dst = buf
        val p = pos
        dst[p] = tag
        PrefixVarint.setLongLE(dst, p + 1, v)
        pos = p + 9
    }

    public fun writeFixed642BTag(tagLE: Short, v: Long) {
        if (buf.size - pos < 10) growBuffer(pos.toLong() + 10L)
        val dst = buf
        val p = pos
        PrefixVarint.setShortLE(dst, p, tagLE)
        PrefixVarint.setLongLE(dst, p + 2, v)
        pos = p + 10
    }

    public fun writeSfixed64(fieldNumber: Int, v: Long) {
        ensureCapacity(17)
        writeTagUnchecked(fieldNumber, WireType.WIRE_SFIXED64)
        PrefixVarint.setLongLE(buf, pos, v)
        pos += 8
    }

    public fun writeFloat32(fieldNumber: Int, v: Float) {
        ensureCapacity(13)
        writeTagUnchecked(fieldNumber, WireType.WIRE_FLOAT32)
        PrefixVarint.setIntLE(buf, pos, v.toRawBits())
        pos += 4
    }

    public fun writeFloat321BTag(tag: Byte, v: Float) {
        writeFixed321BTag(tag, v.toRawBits())
    }

    public fun writeFloat322BTag(tagLE: Short, v: Float) {
        writeFixed322BTag(tagLE, v.toRawBits())
    }

    public fun writeFloat64(fieldNumber: Int, v: Double) {
        ensureCapacity(17)
        writeTagUnchecked(fieldNumber, WireType.WIRE_FLOAT64)
        PrefixVarint.setLongLE(buf, pos, v.toRawBits())
        pos += 8
    }

    public fun writeFloat641BTag(tag: Byte, v: Double) {
        writeFixed641BTag(tag, v.toRawBits())
    }

    public fun writeFloat642BTag(tagLE: Short, v: Double) {
        writeFixed642BTag(tagLE, v.toRawBits())
    }

    private fun writeStringPayloadDirect(s: String, n: Int) {
        if (n <= 127) {
            if (buf.size - pos < 1 + n) growBuffer(pos.toLong() + 1L + n.toLong())
            val lenPos = pos
            var p = lenPos + 1
            val dst = buf
            var allAscii = true
            for (i in 0 until n) {
                val c = s[i].code
                if (c >= 0x80) {
                    allAscii = false
                    break
                }
                dst[p++] = c.toByte()
            }
            if (allAscii) {
                dst[lenPos] = ((n shl 1) or 1).toByte()
                pos = p
                return
            }
        }
        // Zero-temp-allocation direct UTF-8 encoding straight into `buf` with optimistic length prefix.
        val maxUtf8Long = n.toLong() * 3L
        val reservedHdr = if (n > PrefixVarint.MAX_4BYTE.toInt()) 9 else if (n >= 16_384) 4 else 2
        if (maxUtf8Long <= 64L * 1024L * 1024L) {
            ensureCapacityLong(pos.toLong() + reservedHdr.toLong() + maxUtf8Long)
            val lenPos = pos
            val payloadStart = lenPos + reservedHdr
            val utf8Len = platformEncodeUtf8Into(s, buf, payloadStart)
            if (reservedHdr == 2) {
                if (utf8Len <= 127) {
                    // Compact 1-byte length header
                    buf[lenPos] = ((utf8Len shl 1) or 1).toByte()
                    buf.copyInto(buf, lenPos + 1, payloadStart, payloadStart + utf8Len)
                    pos = lenPos + 1 + utf8Len
                    return
                }
                if (utf8Len <= PrefixVarint.MAX_2BYTE.toInt()) {
                    PrefixVarint.writeOverlong2Byte(buf, lenPos, utf8Len)
                    pos = payloadStart + utf8Len
                    return
                }
                val actualHdr = PrefixVarint.encodedLength32(utf8Len)
                ensureCapacity(actualHdr - 2)
                buf.copyInto(buf, lenPos + actualHdr, payloadStart, payloadStart + utf8Len)
                PrefixVarint.writeUint32(buf, lenPos, utf8Len)
                pos = lenPos + actualHdr + utf8Len
                return
            }
            if (reservedHdr == 4) {
                if (utf8Len <= PrefixVarint.MAX_4BYTE.toInt()) {
                    PrefixVarint.setIntLE(buf, lenPos, (utf8Len shl 3) or 4)
                    pos = payloadStart + utf8Len
                    return
                }
                ensureCapacity(5)
                buf.copyInto(buf, lenPos + 9, payloadStart, payloadStart + utf8Len)
                PrefixVarint.writeUint32(buf, lenPos, utf8Len)
                pos = lenPos + 9 + utf8Len
                return
            }
            PrefixVarint.writeUint32(buf, lenPos, utf8Len)
            pos = payloadStart + utf8Len
            return
        }
        val utf8 = platformEncodeUtf8Strict(s)
        val utf8Len = utf8.size
        val hdrLen = PrefixVarint.encodedLength32(utf8Len)
        ensureCapacityLong(pos.toLong() + hdrLen.toLong() + utf8Len.toLong())
        pos = PrefixVarint.writeUint32(buf, pos, utf8Len)
        utf8.copyInto(buf, pos, 0, utf8Len)
        pos += utf8Len
    }

    public fun writeString1BTag(tag: Byte, s: String) {
        val n = s.length
        if (n == 0) {
            if (buf.size - pos < 2) growBuffer(pos.toLong() + 2L)
            val dst = buf
            val p = pos
            dst[p] = tag
            dst[p + 1] = 1
            pos = p + 2
            return
        }
        val dst = buf
        val p = pos
        if (n <= 512 && dst.size - p >= 10 + n * 3) {
            dst[p] = tag
            pos = platformWriteStringDirect(dst, p + 1, s)
            return
        }
        writeString1BTagSlow(tag, s, n)
    }

    private fun writeString1BTagSlow(tag: Byte, s: String, n: Int) {
        if (buf.size - pos < 1) growBuffer(pos.toLong() + 1L)
        buf[pos++] = tag
        writeStringPayloadDirect(s, n)
    }

    public fun writeString2BTag(tagLE: Short, s: String) {
        val n = s.length
        if (n == 0) {
            if (buf.size - pos < 3) growBuffer(pos.toLong() + 3L)
            val dst = buf
            val p = pos
            PrefixVarint.setShortLE(dst, p, tagLE)
            dst[p + 2] = 1
            pos = p + 3
            return
        }
        val dst = buf
        val p = pos
        if (n <= 512 && dst.size - p >= 11 + n * 3) {
            PrefixVarint.setShortLE(dst, p, tagLE)
            pos = platformWriteStringDirect(dst, p + 2, s)
            return
        }
        writeString2BTagSlow(tagLE, s, n)
    }

    private fun writeString2BTagSlow(tagLE: Short, s: String, n: Int) {
        if (buf.size - pos < 2) growBuffer(pos.toLong() + 2L)
        PrefixVarint.setShortLE(buf, pos, tagLE)
        pos += 2
        writeStringPayloadDirect(s, n)
    }

    public fun writeString(fieldNumber: Int, s: String) {
        val tagBytes = if (fieldNumber in 1..7) 1 else if (fieldNumber in 8..1023) 2 else 9
        val n = s.length
        if (n == 0) {
            ensureCapacity(tagBytes + 1)
            writeTagUnchecked(fieldNumber, WireType.WIRE_STRING)
            buf[pos++] = 1
            return
        }
        ensureCapacity(tagBytes)
        writeTagUnchecked(fieldNumber, WireType.WIRE_STRING)
        if (n <= 512 && buf.size - pos >= 9 + n * 3) {
            pos = platformWriteStringDirect(buf, pos, s)
            return
        }
        writeStringPayloadDirect(s, n)
    }

    public fun writeStringElement(s: String) {
        val n = s.length
        if (n == 0) {
            if (buf.size - pos < 1) growBuffer(pos.toLong() + 1L)
            buf[pos++] = 1
            return
        }
        val dst = buf
        val p = pos
        if (n <= 512 && dst.size - p >= 9 + n * 3) {
            pos = platformWriteStringDirect(dst, p, s)
            return
        }
        writeStringPayloadDirect(s, n)
    }

    public fun writeBytes(fieldNumber: Int, data: ByteArray) {
        val len = data.size
        val tagBytes = if (fieldNumber in 1..7) 1 else if (fieldNumber in 8..1023) 2 else 9
        ensureCapacityLong(pos.toLong() + tagBytes.toLong() + PrefixVarint.encodedLength32(len).toLong() + len.toLong())
        writeTagUnchecked(fieldNumber, WireType.WIRE_BYTES)
        pos = PrefixVarint.writeUint32(buf, pos, len)
        if (len > 0) {
            data.copyInto(buf, pos, 0, len)
            pos += len
        }
    }

    public fun writeBytesElement(data: ByteArray) {
        val len = data.size
        ensureCapacityLong(pos.toLong() + 9L + len.toLong())
        pos = PrefixVarint.writeUint32(buf, pos, len)
        if (len > 0) {
            data.copyInto(buf, pos, 0, len)
            pos += len
        }
    }

    // ========================================================================
    // Stackless Single-Pass Containers
    // ========================================================================

    public fun beginSubMsg1BTag(tag: Byte): Int {
        if (depth >= WireType.MAX_CONTAINER_DEPTH) {
            throw OmniBufException(
                "omnibuf: container nesting depth exceeds MaxNestingDepth (${WireType.MAX_CONTAINER_DEPTH})"
            )
        }
        if (buf.size - pos < 3) growBuffer(pos.toLong() + 3L)
        val p = pos
        buf[p] = tag
        val lenPos = p + 1
        pos = lenPos + 2
        depth++
        return lenPos
    }

    public fun beginSubMsg2BTag(tagLE: Short): Int {
        if (depth >= WireType.MAX_CONTAINER_DEPTH) {
            throw OmniBufException(
                "omnibuf: container nesting depth exceeds MaxNestingDepth (${WireType.MAX_CONTAINER_DEPTH})"
            )
        }
        if (buf.size - pos < 4) growBuffer(pos.toLong() + 4L)
        val p = pos
        PrefixVarint.setShortLE(buf, p, tagLE)
        val lenPos = p + 2
        pos = lenPos + 2
        depth++
        return lenPos
    }

    public fun beginTypedArray1BTag(tag: Byte, elemWireType: Byte, count: Int): Int {
        if (depth >= WireType.MAX_CONTAINER_DEPTH) {
            throw OmniBufException(
                "omnibuf: container nesting depth exceeds MaxNestingDepth (${WireType.MAX_CONTAINER_DEPTH})"
            )
        }
        if (buf.size - pos < 13) growBuffer(pos.toLong() + 13L)
        val dst = buf
        val p = pos
        dst[p] = tag
        val lenPos = p + 1
        dst[lenPos + 2] = elemWireType
        pos = PrefixVarint.writeUint32(dst, lenPos + 3, count)
        depth++
        return lenPos
    }

    public fun beginTypedArray2BTag(tagLE: Short, elemWireType: Byte, count: Int): Int {
        if (depth >= WireType.MAX_CONTAINER_DEPTH) {
            throw OmniBufException(
                "omnibuf: container nesting depth exceeds MaxNestingDepth (${WireType.MAX_CONTAINER_DEPTH})"
            )
        }
        if (buf.size - pos < 14) growBuffer(pos.toLong() + 14L)
        val dst = buf
        val p = pos
        PrefixVarint.setShortLE(dst, p, tagLE)
        val lenPos = p + 2
        dst[lenPos + 2] = elemWireType
        pos = PrefixVarint.writeUint32(dst, lenPos + 3, count)
        depth++
        return lenPos
    }

    public fun beginSubMsgFast(fieldNumber: Int, largeHint: Boolean = false): Int {
        if (fieldNumber < 0 || fieldNumber > WireType.MAX_FIELD_NUMBER) {
            throw OmniBufException("omnibuf: field number out of range: $fieldNumber")
        }
        if (depth >= WireType.MAX_CONTAINER_DEPTH) {
            throw OmniBufException(
                "omnibuf: container nesting depth exceeds MaxNestingDepth (${WireType.MAX_CONTAINER_DEPTH})"
            )
        }
        val tagBytes = if (fieldNumber in 0..7) 1 else if (fieldNumber < 1024) 2 else 9
        ensureCapacity(tagBytes + if (largeHint) 4 else 2)
        if (fieldNumber == 0) {
            buf[pos++] = WireType.FIELD0_TAG_BYTE
        } else {
            writeTagUnchecked(fieldNumber, WireType.WIRE_SUB_MSG)
        }
        val lenPos = pos
        depth++
        return if (largeHint) {
            pos = lenPos + 4
            lenPos.inv()
        } else {
            pos = lenPos + 2
            lenPos
        }
    }

    public fun beginInlineSubMsgFast(largeHint: Boolean = false): Int {
        if (depth >= WireType.MAX_CONTAINER_DEPTH) {
            throw OmniBufException(
                "omnibuf: container nesting depth exceeds MaxNestingDepth (${WireType.MAX_CONTAINER_DEPTH})"
            )
        }
        return if (largeHint) {
            ensureCapacity(4)
            val lenPos = pos
            pos = lenPos + 4
            depth++
            lenPos.inv()
        } else {
            ensureCapacity(2)
            val lenPos = pos
            pos = lenPos + 2
            depth++
            lenPos
        }
    }

    public fun beginTypedArrayFast(
        fieldNumber: Int,
        elemWireType: Int,
        count: Int,
        largeHint: Boolean = false,
    ): Int {
        if (fieldNumber <= 0 || fieldNumber > WireType.MAX_FIELD_NUMBER) {
            throw OmniBufException("omnibuf: invalid array field number: $fieldNumber")
        }
        if (!WireType.isValidArrayElemWireType(elemWireType)) {
            throw OmniBufException("omnibuf: invalid array element wire type: $elemWireType")
        }
        if (count < 0) {
            throw OmniBufException("omnibuf: negative array element count: $count")
        }
        if (depth >= WireType.MAX_CONTAINER_DEPTH) {
            throw OmniBufException(
                "omnibuf: container nesting depth exceeds MaxNestingDepth (${WireType.MAX_CONTAINER_DEPTH})"
            )
        }
        val hdrSize = if (largeHint) 4 else 2
        val tagBytes = if (fieldNumber < 8) 1 else if (fieldNumber < 1024) 2 else 9
        ensureCapacity(tagBytes + hdrSize + 1 + PrefixVarint.encodedLength32(count))
        writeTagUnchecked(fieldNumber, WireType.WIRE_ARRAY)
        val lenPos = pos
        buf[lenPos + hdrSize] = elemWireType.toByte()
        pos = PrefixVarint.writeUint32(buf, lenPos + hdrSize + 1, count)
        depth++
        return if (largeHint) lenPos.inv() else lenPos
    }

    public fun beginInlineTypedArrayFast(
        elemWireType: Int,
        count: Int,
        largeHint: Boolean = false,
    ): Int {
        if (!WireType.isValidArrayElemWireType(elemWireType)) {
            throw OmniBufException("omnibuf: invalid array element wire type: $elemWireType")
        }
        if (count < 0) {
            throw OmniBufException("omnibuf: negative array element count: $count")
        }
        if (depth >= WireType.MAX_CONTAINER_DEPTH) {
            throw OmniBufException(
                "omnibuf: container nesting depth exceeds MaxNestingDepth (${WireType.MAX_CONTAINER_DEPTH})"
            )
        }
        val hdrSize = if (largeHint) 4 else 2
        ensureCapacity(hdrSize + 1 + PrefixVarint.encodedLength32(count))
        val lenPos = pos
        buf[lenPos + hdrSize] = elemWireType.toByte()
        pos = PrefixVarint.writeUint32(buf, lenPos + hdrSize + 1, count)
        depth++
        return if (largeHint) lenPos.inv() else lenPos
    }

    public fun beginTypedMapFast(
        fieldNumber: Int,
        keyWireType: Int,
        valWireType: Int,
        count: Int,
    ): Int {
        if (fieldNumber <= 0 || fieldNumber > WireType.MAX_FIELD_NUMBER) {
            throw OmniBufException("omnibuf: invalid map field number: $fieldNumber")
        }
        if (!WireType.isValidMapKeyWireType(keyWireType)) {
            throw OmniBufException("omnibuf: invalid map key wire type: $keyWireType")
        }
        if (!WireType.isValidMapValWireType(valWireType)) {
            throw OmniBufException("omnibuf: invalid map value wire type: $valWireType")
        }
        if (count < 0) {
            throw OmniBufException("omnibuf: negative map entry count: $count")
        }
        if (depth >= WireType.MAX_CONTAINER_DEPTH) {
            throw OmniBufException(
                "omnibuf: container nesting depth exceeds MaxNestingDepth (${WireType.MAX_CONTAINER_DEPTH})"
            )
        }
        ensureCapacity(22)
        writeTagUnchecked(fieldNumber, WireType.WIRE_MAP)
        val lenPos = pos
        buf[lenPos + 2] = keyWireType.toByte()
        buf[lenPos + 3] = valWireType.toByte()
        pos = PrefixVarint.writeUint32(buf, lenPos + 4, count)
        depth++
        return lenPos
    }

    public fun beginInlineTypedMapFast(
        keyWireType: Int,
        valWireType: Int,
        count: Int,
    ): Int {
        if (!WireType.isValidMapKeyWireType(keyWireType)) {
            throw OmniBufException("omnibuf: invalid map key wire type: $keyWireType")
        }
        if (!WireType.isValidMapValWireType(valWireType)) {
            throw OmniBufException("omnibuf: invalid map value wire type: $valWireType")
        }
        if (count < 0) {
            throw OmniBufException("omnibuf: negative map entry count: $count")
        }
        if (depth >= WireType.MAX_CONTAINER_DEPTH) {
            throw OmniBufException(
                "omnibuf: container nesting depth exceeds MaxNestingDepth (${WireType.MAX_CONTAINER_DEPTH})"
            )
        }
        ensureCapacity(13)
        val lenPos = pos
        buf[lenPos + 2] = keyWireType.toByte()
        buf[lenPos + 3] = valWireType.toByte()
        pos = PrefixVarint.writeUint32(buf, lenPos + 4, count)
        depth++
        return lenPos
    }

    public fun endContainerAt(token: Int) {
        if (depth <= 0) {
            throw OmniBufException("omnibuf: endContainerAt with no open container")
        }
        depth--
        if (token >= 0) {
            val payloadStart = token + 2
            val subLen = pos - payloadStart
            if (subLen <= PrefixVarint.MAX_2BYTE.toInt()) {
                PrefixVarint.writeOverlong2Byte(buf, token, subLen)
                return
            }
            backpatchLargeContainer(token, payloadStart, subLen)
            return
        }
        val lenPos = token.inv()
        val payloadStart = lenPos + 4
        val subLen = pos - payloadStart
        if (subLen > PrefixVarint.MAX_2BYTE.toInt() && subLen <= PrefixVarint.MAX_4BYTE.toInt()) {
            PrefixVarint.setIntLE(buf, lenPos, (subLen shl 3) or 4)
            return
        }
        backpatchHintedContainerFallback(lenPos, payloadStart, subLen)
    }

    private fun backpatchLargeContainer(lenPos: Int, payloadStart: Int, subLen: Int) {
        if (subLen <= PrefixVarint.MAX_4BYTE.toInt()) {
            ensureCapacity(2)
            buf.copyInto(buf, lenPos + 4, payloadStart, payloadStart + subLen)
            PrefixVarint.writeUint32(buf, lenPos, subLen)
            pos += 2
            return
        }
        ensureCapacity(7)
        buf.copyInto(buf, lenPos + 9, payloadStart, payloadStart + subLen)
        PrefixVarint.write(buf, lenPos, subLen.toLong())
        pos += 7
    }

    private fun backpatchHintedContainerFallback(lenPos: Int, payloadStart: Int, subLen: Int) {
        if (subLen <= PrefixVarint.MAX_2BYTE.toInt()) {
            buf.copyInto(buf, lenPos + 2, payloadStart, payloadStart + subLen)
            PrefixVarint.writeOverlong2Byte(buf, lenPos, subLen)
            pos -= 2
            return
        }
        ensureCapacity(5)
        buf.copyInto(buf, lenPos + 9, payloadStart, payloadStart + subLen)
        PrefixVarint.write(buf, lenPos, subLen.toLong())
        pos += 5
    }

    // ========================================================================
    // Stack-Based Container API
    // ========================================================================

    public fun beginSubMsg(fieldNumber: Int) {
        pushContainer(beginSubMsgFast(fieldNumber, false))
    }

    public fun endSubMsg() {
        if (stackDepth <= 0) throw OmniBufException("omnibuf: endSubMsg with no open container")
        endContainerAt(lenStack!![--stackDepth])
    }

    public fun beginInlineSubMsg() {
        pushContainer(beginInlineSubMsgFast(false))
    }

    public fun endInlineSubMsg() {
        if (stackDepth <= 0) throw OmniBufException("omnibuf: endInlineSubMsg with no open container")
        endContainerAt(lenStack!![--stackDepth])
    }

    public fun beginTypedArray(fieldNumber: Int, elemWireType: Int, count: Int) {
        pushContainer(beginTypedArrayFast(fieldNumber, elemWireType, count, false))
    }

    public fun endTypedArray() {
        if (stackDepth <= 0) throw OmniBufException("omnibuf: endTypedArray with no open container")
        endContainerAt(lenStack!![--stackDepth])
    }

    public fun beginTypedMap(fieldNumber: Int, keyWireType: Int, valWireType: Int, count: Int) {
        pushContainer(beginTypedMapFast(fieldNumber, keyWireType, valWireType, count))
    }

    public fun endTypedMap() {
        if (stackDepth <= 0) throw OmniBufException("omnibuf: endTypedMap with no open container")
        endContainerAt(lenStack!![--stackDepth])
    }

    public companion object {
        private const val MAX_ARRAY_SIZE: Int = Int.MAX_VALUE - 8

        /**
         * Returns entries of [map], sorted according to OmniBuf v1 Section 6.6 when
         * [deterministic] is `true`.
         */
        public fun <K, V> sortMapEntries(
            map: Map<K, V>,
            keyWireType: Int,
            deterministic: Boolean,
        ): List<Map.Entry<K, V>> {
            val entries = map.entries.toMutableList()
            if (!deterministic || entries.size <= 1) return entries
            entries.sortWith { a, b -> compareMapKeys(a.key, b.key, keyWireType) }
            return entries
        }

        public fun compareMapKeys(a: Any?, b: Any?, keyWireType: Int): Int =
            when (keyWireType) {
                WireType.WIRE_STRING -> Utf8Codec.compareUtf8(a as String, b as String)
                WireType.WIRE_BOOL_FALSE -> (a as Boolean).compareTo(b as Boolean)
                WireType.WIRE_UINT, WireType.WIRE_FIXED64 -> toUnsignedKeyLong(a).compareTo(toUnsignedKeyLong(b))
                WireType.WIRE_FIXED32 -> toUnsignedKeyInt(a).compareTo(toUnsignedKeyInt(b))
                WireType.WIRE_SINT, WireType.WIRE_SFIXED64 -> toSignedKeyLong(a).compareTo(toSignedKeyLong(b))
                WireType.WIRE_SFIXED32 -> toSignedKeyInt(a).compareTo(toSignedKeyInt(b))
                else -> throw OmniBufException("omnibuf: unsupported map key wire type for sorting: $keyWireType")
            }

        private fun toUnsignedKeyLong(v: Any?): ULong =
            when (v) {
                is ULong -> v
                is UInt -> v.toULong()
                is UShort -> v.toULong()
                is UByte -> v.toULong()
                is Int -> (v.toLong() and 0xFFFF_FFFFL).toULong()
                is Long -> v.toULong()
                is Number -> v.toLong().toULong()
                else -> throw OmniBufException("omnibuf: expected integer map key, got ${v?.let { it::class }}")
            }

        private fun toUnsignedKeyInt(v: Any?): UInt =
            when (v) {
                is UInt -> v
                is ULong -> v.toUInt()
                is Int -> v.toUInt()
                is Long -> v.toUInt()
                is Number -> v.toInt().toUInt()
                else -> throw OmniBufException("omnibuf: expected 32-bit integer map key, got ${v?.let { it::class }}")
            }

        private fun toSignedKeyLong(v: Any?): Long =
            when (v) {
                is Long -> v
                is Int -> v.toLong()
                is Short -> v.toLong()
                is Byte -> v.toLong()
                is Number -> v.toLong()
                else -> throw OmniBufException("omnibuf: expected signed integer map key, got ${v?.let { it::class }}")
            }

        public fun acquire(): WireEncoder = platformAcquireEncoder()

        private fun toSignedKeyInt(v: Any?): Int =
            when (v) {
                is Int -> v
                is Long -> v.toInt()
                is Short -> v.toInt()
                is Byte -> v.toInt()
                is Number -> v.toInt()
                else -> throw OmniBufException("omnibuf: expected signed 32-bit map key, got ${v?.let { it::class }}")
            }
    }
}
