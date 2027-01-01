package com.omnibuf

/**
 * Pure Kotlin Multiplatform binary decoder, container-limit reader, and strict wire validator
 * for OmniBuf v1 packets.
 */
public class WireDecoder(
    buf: ByteArray,
    offset: Int = 0,
    length: Int = buf.size - offset,
    options: UnmarshalOptions = UnmarshalOptions.DEFAULT,
) {
    public data class Slice(val offset: Int, val length: Int) {
        public val end: Int get() = offset + length
    }

    public data class ArrayHeader(
        val elemWireType: Int,
        val count: Int,
        val payloadStart: Int,
        val payloadEnd: Int,
    )

    public data class MapHeader(
        val keyWireType: Int,
        val valWireType: Int,
        val count: Int,
        val payloadStart: Int,
        val payloadEnd: Int,
    )

    public var buffer: ByteArray = EMPTY_BYTES
        private set
    public var position: Int = 0
        private set
    public var limit: Int = 0
        private set
    public var maxMessageBytes: Int = UnmarshalOptions.DEFAULT_MAX_MESSAGE_BYTES
        private set
    public var maxCollectionElements: Int = UnmarshalOptions.DEFAULT_MAX_COLLECTION_ELEMENTS
        private set
    public var maxNestingDepth: Int = UnmarshalOptions.DEFAULT_MAX_NESTING_DEPTH
        private set

    init {
        reset(buf, offset, length, options)
    }

    public fun reset(
        buf: ByteArray,
        offset: Int = 0,
        length: Int = buf.size - offset,
        options: UnmarshalOptions = UnmarshalOptions.DEFAULT,
    ) {
        if (offset < 0 || length < 0 || length > buf.size - offset) {
            throw OmniBufException("omnibuf: packet slice out of bounds")
        }
        if (length > options.maxMessageBytes) {
            throw OmniBufException(
                "omnibuf: packet length $length exceeds maxMessageBytes (${options.maxMessageBytes})"
            )
        }
        this.buffer = buf
        this.position = offset
        this.limit = offset + length
        this.maxMessageBytes = options.maxMessageBytes
        this.maxCollectionElements = options.maxCollectionElements
        this.maxNestingDepth = options.maxNestingDepth
    }

    public fun hasRemaining(): Boolean = position < limit

    public fun setPosition(newPos: Int) {
        if (newPos < 0 || newPos > limit) {
            throw OmniBufException("omnibuf: cursor position out of bounds: $newPos")
        }
        position = newPos
    }

    public fun setSlice(newPos: Int, newLimit: Int): Int {
        if (newPos < 0 || newLimit < newPos || newLimit > buffer.size) {
            throw OmniBufException("omnibuf: slice bounds out of range")
        }
        val saved = limit
        position = newPos
        limit = newLimit
        return saved
    }

    public fun restoreLimit(savedLimit: Int) {
        limit = savedLimit
    }

    public fun endContainer(savedLimit: Int) {
        if (position != limit) {
            throw OmniBufException("omnibuf: container has trailing payload bytes")
        }
        limit = savedLimit
    }

    public fun readVarint(): Long {
        val p = position
        val lim = limit
        if (p >= lim) {
            throw OmniBufException("omnibuf: unexpected EOF reading prefix-varint")
        }
        val b = buffer
        val b0 = b[p].toInt() and 0xFF
        if ((b0 and 1) != 0) {
            position = p + 1
            return (b0 ushr 1).toLong()
        }
        if ((b0 and 2) != 0) {
            if (lim - p < 2) {
                throw OmniBufException("omnibuf: truncated 2-byte prefix-varint")
            }
            position = p + 2
            return (((b0 or ((b[p + 1].toInt() and 0xFF) shl 8))) ushr 2).toLong()
        }
        if ((b0 and 4) != 0) {
            if (lim - p < 4) {
                throw OmniBufException("omnibuf: truncated 4-byte prefix-varint")
            }
            position = p + 4
            return (PrefixVarint.getIntLE(b, p) ushr 3).toLong()
        }
        if (b0 == 0) {
            if (lim - p < 9) {
                throw OmniBufException("omnibuf: truncated 9-byte prefix-varint")
            }
            position = p + 9
            return PrefixVarint.getLongLE(b, p + 1)
        }
        throw OmniBufException(
            "omnibuf: reserved prefix-varint marker 0x${b0.toString(16).padStart(2, '0')}"
        )
    }

    public fun readTag(): Long {
        val tag = readVarint()
        val fnum = tag ushr 4
        if (fnum.toULong() > WireType.MAX_FIELD_NUMBER.toULong()) {
            throw OmniBufException("omnibuf: field number exceeds maximum: ${fnum.toULong()}")
        }
        if (fnum == 0L && (tag and 0x0FL).toInt() != WireType.WIRE_SUB_MSG) {
            throw OmniBufException("omnibuf: Field #0 requires WireSubMsg")
        }
        return tag
    }

    public fun readUint32(): Int = readVarint().toInt()
    public fun readUint64(): Long = readVarint()
    public fun readSint32(): Int = PrefixVarint.decodeZigZag32(readVarint())
    public fun readSint64(): Long = PrefixVarint.decodeZigZag64(readVarint())

    public fun readContainerBool(): Boolean {
        if (position >= limit) {
            throw OmniBufException("omnibuf: truncated boolean in container")
        }
        val b = buffer[position++].toInt() and 0xFF
        if (b > 1) {
            throw OmniBufException("omnibuf: invalid boolean byte in container: $b")
        }
        return b == 1
    }

    public fun readFixed32(): Int {
        if (limit - position < 4) throw OmniBufException("omnibuf: truncated fixed32")
        val v = PrefixVarint.getIntLE(buffer, position)
        position += 4
        return v
    }

    public fun readSfixed32(): Int = readFixed32()

    public fun readFixed64(): Long {
        if (limit - position < 8) throw OmniBufException("omnibuf: truncated fixed64")
        val v = PrefixVarint.getLongLE(buffer, position)
        position += 8
        return v
    }

    public fun readSfixed64(): Long = readFixed64()

    public fun readFloat32(): Float = Float.fromBits(readFixed32())

    public fun readFloat64(): Double = Double.fromBits(readFixed64())

    public fun readLengthPrefixedLimit(minLen: Int): Int {
        val packed = PrefixVarint.readLengthSlicePacked(buffer, position, limit, minLen)
        val start = (packed ushr 32).toInt()
        val end = packed.toInt()
        val savedLimit = limit
        position = start
        limit = end
        return savedLimit
    }

    public fun readString(): String {
        val packed = PrefixVarint.readLengthSlicePacked(buffer, position, limit, 0)
        val start = (packed ushr 32).toInt()
        val end = packed.toInt()
        position = end
        return Utf8Codec.decodeStrict(buffer, start, end - start)
    }

    public fun readBytes(): ByteArray {
        val packed = PrefixVarint.readLengthSlicePacked(buffer, position, limit, 0)
        val start = (packed ushr 32).toInt()
        val end = packed.toInt()
        position = end
        return if (start == end) EMPTY_BYTES else buffer.copyOfRange(start, end)
    }

    /**
     * Enters a [WireType.WIRE_ARRAY] container, validates its header and element wire type,
     * and returns packed `(savedLimit << 32) | count`. If `count == 0`, advances past the
     * empty array and returns `-1L`.
     */
    public fun beginArray(expectedElemWT: Int, depth: Int): Long {
        if (depth + 1 > maxNestingDepth) {
            throw OmniBufException("omnibuf: WireArray exceeds MaxNestingDepth ($maxNestingDepth)")
        }
        val packed = PrefixVarint.readLengthSlicePacked(buffer, position, limit, 2)
        val start = (packed ushr 32).toInt()
        val end = packed.toInt()
        val hdr = parseArrayHeader(buffer, start, end, maxCollectionElements)
        if (hdr.elemWireType != expectedElemWT) {
            throw OmniBufException(
                "omnibuf: WireArray element type mismatch: expected ${WireType.nameOf(expectedElemWT)}, got ${WireType.nameOf(hdr.elemWireType)}"
            )
        }
        if (hdr.count == 0) {
            position = end
            return -1L
        }
        val savedLimit = limit
        position = hdr.payloadStart
        limit = hdr.payloadEnd
        return (savedLimit.toLong() shl 32) or (hdr.count.toLong() and 0xFFFF_FFFFL)
    }

    /**
     * Enters a [WireType.WIRE_MAP] container, validates its header and key/value wire types,
     * and returns packed `(savedLimit << 32) | count`. If `count == 0`, advances past the
     * empty map and returns `-1L`.
     */
    public fun beginMap(expectedKeyWT: Int, expectedValWT: Int, depth: Int): Long {
        if (depth + 1 > maxNestingDepth) {
            throw OmniBufException("omnibuf: WireMap exceeds MaxNestingDepth ($maxNestingDepth)")
        }
        val packed = PrefixVarint.readLengthSlicePacked(buffer, position, limit, 3)
        val start = (packed ushr 32).toInt()
        val end = packed.toInt()
        val hdr = parseMapHeader(buffer, start, end, maxCollectionElements)
        if (hdr.keyWireType != expectedKeyWT || hdr.valWireType != expectedValWT) {
            throw OmniBufException(
                "omnibuf: WireMap type mismatch: expected ${WireType.nameOf(expectedKeyWT)}->${WireType.nameOf(expectedValWT)}, " +
                    "got ${WireType.nameOf(hdr.keyWireType)}->${WireType.nameOf(hdr.valWireType)}"
            )
        }
        if (hdr.count == 0) {
            position = end
            return -1L
        }
        val savedLimit = limit
        position = hdr.payloadStart
        limit = hdr.payloadEnd
        return (savedLimit.toLong() shl 32) or (hdr.count.toLong() and 0xFFFF_FFFFL)
    }

    public fun skipOrValidateUnknown(fieldNumber: Int, wireType: Int, depth: Int) {
        if (fieldNumber == 0) {
            if (wireType != WireType.WIRE_SUB_MSG) {
                throw OmniBufException("omnibuf: Field #0 requires WireSubMsg")
            }
            val packed = PrefixVarint.readLengthSlicePacked(buffer, position, limit, 0)
            val start = (packed ushr 32).toInt()
            val end = packed.toInt()
            position = end
            SchemaMeta.decode(buffer, start, end - start, depth + 1, maxNestingDepth, maxCollectionElements)
            return
        }
        position = validateValue(buffer, position, limit, wireType, depth, maxNestingDepth, maxCollectionElements)
    }

    public companion object {
        public const val MAX_CONTAINER_DEPTH: Int = WireType.MAX_CONTAINER_DEPTH
        private val EMPTY_BYTES = ByteArray(0)

        public fun readLengthSlice(buf: ByteArray, pos: Int, limit: Int, minLen: Int): Slice {
            val packed = PrefixVarint.readLengthSlicePacked(buf, pos, limit, minLen)
            val start = (packed ushr 32).toInt()
            val end = packed.toInt()
            return Slice(start, end - start)
        }

        public fun isValidArrayHeader(buf: ByteArray, bodyStart: Int, bodyEnd: Int): Boolean {
            if (bodyEnd - bodyStart < 2) return false
            val elemType = buf[bodyStart].toInt() and 0xFF
            if (!WireType.isValidArrayElemWireType(elemType)) return false
            val cPos = bodyStart + 1
            val b0 = buf[cPos].toInt() and 0xFF
            val countLong: ULong
            val payloadStart: Int
            when (b0.countTrailingZeroBits()) {
                0 -> {
                    countLong = (b0 ushr 1).toULong()
                    payloadStart = cPos + 1
                }
                1 -> {
                    if (bodyEnd - cPos < 2) return false
                    countLong = (PrefixVarint.getUShortLE(buf, cPos) ushr 2).toULong()
                    payloadStart = cPos + 2
                }
                2 -> {
                    if (bodyEnd - cPos < 4) return false
                    countLong = ((PrefixVarint.getIntLE(buf, cPos).toLong() and 0xFFFF_FFFFL) ushr 3).toULong()
                    payloadStart = cPos + 4
                }
                32 -> {
                    if (bodyEnd - cPos < 9) return false
                    countLong = PrefixVarint.getLongLE(buf, cPos + 1).toULong()
                    payloadStart = cPos + 9
                }
                else -> return false
            }
            val remaining = bodyEnd - payloadStart
            if (countLong > remaining.toULong()) return false
            val count = countLong.toInt()
            val fixedWidth = WireType.fixedElementWidth(elemType)
            if (fixedWidth > 0) {
                return remaining % fixedWidth == 0 && count == remaining / fixedWidth
            }
            return count != 0 || remaining == 0
        }

        public fun isValidMapHeader(buf: ByteArray, bodyStart: Int, bodyEnd: Int): Boolean {
            if (bodyEnd - bodyStart < 3) return false
            val keyWT = buf[bodyStart].toInt() and 0xFF
            val valWT = buf[bodyStart + 1].toInt() and 0xFF
            if (!WireType.isValidMapKeyWireType(keyWT) || !WireType.isValidMapValWireType(valWT)) return false
            val cPos = bodyStart + 2
            val b0 = buf[cPos].toInt() and 0xFF
            val countLong: ULong
            val payloadStart: Int
            when (b0.countTrailingZeroBits()) {
                0 -> {
                    countLong = (b0 ushr 1).toULong()
                    payloadStart = cPos + 1
                }
                1 -> {
                    if (bodyEnd - cPos < 2) return false
                    countLong = (PrefixVarint.getUShortLE(buf, cPos) ushr 2).toULong()
                    payloadStart = cPos + 2
                }
                2 -> {
                    if (bodyEnd - cPos < 4) return false
                    countLong = ((PrefixVarint.getIntLE(buf, cPos).toLong() and 0xFFFF_FFFFL) ushr 3).toULong()
                    payloadStart = cPos + 4
                }
                32 -> {
                    if (bodyEnd - cPos < 9) return false
                    countLong = PrefixVarint.getLongLE(buf, cPos + 1).toULong()
                    payloadStart = cPos + 9
                }
                else -> return false
            }
            val remaining = bodyEnd - payloadStart
            if (countLong == 0UL) return remaining == 0
            return countLong <= (remaining / 2).toULong()
        }

        public fun parseArrayHeader(
            buf: ByteArray,
            bodyStart: Int,
            bodyEnd: Int,
            maxCollectionElements: Int = UnmarshalOptions.DEFAULT_MAX_COLLECTION_ELEMENTS,
        ): ArrayHeader {
            if (bodyEnd - bodyStart < 2) {
                throw OmniBufException("omnibuf: WireArray body shorter than 2 bytes")
            }
            val elemType = buf[bodyStart].toInt() and 0xFF
            if (!WireType.isValidArrayElemWireType(elemType)) {
                throw OmniBufException("omnibuf: invalid WireArray element type: $elemType")
            }
            val countVar = PrefixVarint.decode(buf, bodyStart + 1, bodyEnd)
            val countUL = countVar.value.toULong()
            val payloadStart = bodyStart + 1 + countVar.bytesRead
            val remaining = bodyEnd - payloadStart
            if (countUL > remaining.toULong()) {
                throw OmniBufException("omnibuf: WireArray count exceeds remaining payload bytes")
            }
            if (countUL > maxCollectionElements.toULong()) {
                throw OmniBufException(
                    "omnibuf: WireArray count $countUL exceeds maxCollectionElements ($maxCollectionElements)"
                )
            }
            val count = countUL.toInt()
            val fixedWidth = WireType.fixedElementWidth(elemType)
            if (fixedWidth > 0) {
                if (remaining % fixedWidth != 0 || count != remaining / fixedWidth) {
                    throw OmniBufException("omnibuf: WireArray fixed-width count/byte-length mismatch")
                }
            } else if (count == 0 && remaining != 0) {
                throw OmniBufException("omnibuf: empty WireArray has trailing payload bytes")
            }
            return ArrayHeader(elemType, count, payloadStart, bodyEnd)
        }

        public fun parseMapHeader(
            buf: ByteArray,
            bodyStart: Int,
            bodyEnd: Int,
            maxCollectionElements: Int = UnmarshalOptions.DEFAULT_MAX_COLLECTION_ELEMENTS,
        ): MapHeader {
            if (bodyEnd - bodyStart < 3) {
                throw OmniBufException("omnibuf: WireMap body shorter than 3 bytes")
            }
            val keyWT = buf[bodyStart].toInt() and 0xFF
            val valWT = buf[bodyStart + 1].toInt() and 0xFF
            if (!WireType.isValidMapKeyWireType(keyWT) || !WireType.isValidMapValWireType(valWT)) {
                throw OmniBufException("omnibuf: invalid WireMap key/value wire types: $keyWT/$valWT")
            }
            val countVar = PrefixVarint.decode(buf, bodyStart + 2, bodyEnd)
            val countUL = countVar.value.toULong()
            val payloadStart = bodyStart + 2 + countVar.bytesRead
            val remaining = bodyEnd - payloadStart
            if (countUL == 0UL) {
                if (remaining != 0) {
                    throw OmniBufException("omnibuf: empty WireMap has trailing payload bytes")
                }
            } else if (countUL > (remaining / 2).toULong()) {
                throw OmniBufException("omnibuf: WireMap count exceeds remaining key/value capacity")
            }
            if (countUL > maxCollectionElements.toULong()) {
                throw OmniBufException(
                    "omnibuf: WireMap count $countUL exceeds maxCollectionElements ($maxCollectionElements)"
                )
            }
            return MapHeader(keyWT, valWT, countUL.toInt(), payloadStart, bodyEnd)
        }

        public fun tryFastSkipValue(buf: ByteArray, pos: Int, limit: Int, wireType: Int): Int {
            if (pos < 0 || limit < 0 || pos > limit || limit > buf.size) return -1
            return when (wireType) {
                WireType.WIRE_UINT, WireType.WIRE_SINT -> PrefixVarint.skipVarint(buf, pos, limit)
                WireType.WIRE_BOOL_FALSE, WireType.WIRE_BOOL_TRUE -> pos
                WireType.WIRE_FIXED32, WireType.WIRE_SFIXED32, WireType.WIRE_FLOAT32 ->
                    if (limit - pos >= 4) pos + 4 else -1
                WireType.WIRE_FIXED64, WireType.WIRE_SFIXED64, WireType.WIRE_FLOAT64 ->
                    if (limit - pos >= 8) pos + 8 else -1
                WireType.WIRE_STRING, WireType.WIRE_BYTES, WireType.WIRE_SUB_MSG -> {
                    val packed = PrefixVarint.tryReadLengthSlicePacked(buf, pos, limit, 0)
                    if (packed < 0L) -1 else packed.toInt()
                }
                WireType.WIRE_ARRAY -> {
                    val packed = PrefixVarint.tryReadLengthSlicePacked(buf, pos, limit, 2)
                    if (packed < 0L) -1 else packed.toInt()
                }
                WireType.WIRE_MAP -> {
                    val packed = PrefixVarint.tryReadLengthSlicePacked(buf, pos, limit, 3)
                    if (packed < 0L) -1 else packed.toInt()
                }
                WireType.WIRE_EXTENDED -> {
                    val packed = PrefixVarint.tryReadLengthSlicePacked(buf, pos, limit, 1)
                    if (packed < 0L) -1 else packed.toInt()
                }
                else -> -1
            }
        }

        public fun validateValue(
            buf: ByteArray,
            pos: Int,
            limit: Int,
            wireType: Int,
            depth: Int,
            maxNestingDepth: Int = MAX_CONTAINER_DEPTH,
            maxCollectionElements: Int = UnmarshalOptions.DEFAULT_MAX_COLLECTION_ELEMENTS,
        ): Int {
            if (depth > maxNestingDepth) {
                throw OmniBufException("omnibuf: nesting depth $depth exceeds MaxNestingDepth ($maxNestingDepth)")
            }
            if (pos < 0 || limit < 0 || pos > limit || limit > buf.size) {
                throw OmniBufException("omnibuf: offset out of bounds: $pos")
            }
            return when (wireType) {
                WireType.WIRE_UINT, WireType.WIRE_SINT -> {
                    val next = PrefixVarint.skipVarint(buf, pos, limit)
                    if (next < 0) PrefixVarint.decode(buf, pos, limit)
                    next
                }
                WireType.WIRE_BOOL_FALSE, WireType.WIRE_BOOL_TRUE -> pos
                WireType.WIRE_FIXED32, WireType.WIRE_SFIXED32, WireType.WIRE_FLOAT32 -> {
                    if (limit - pos < 4) throw OmniBufException("omnibuf: truncated 32-bit scalar at $pos")
                    pos + 4
                }
                WireType.WIRE_FIXED64, WireType.WIRE_SFIXED64, WireType.WIRE_FLOAT64 -> {
                    if (limit - pos < 8) throw OmniBufException("omnibuf: truncated 64-bit scalar at $pos")
                    pos + 8
                }
                WireType.WIRE_STRING -> {
                    val packed = PrefixVarint.readLengthSlicePacked(buf, pos, limit, 0)
                    val start = (packed ushr 32).toInt()
                    val end = packed.toInt()
                    if (!Utf8Codec.isValidUtf8(buf, start, end - start)) {
                        throw OmniBufException("omnibuf: invalid UTF-8 in WireString at $pos")
                    }
                    end
                }
                WireType.WIRE_BYTES -> PrefixVarint.readLengthSlicePacked(buf, pos, limit, 0).toInt()
                WireType.WIRE_SUB_MSG -> {
                    val packed = PrefixVarint.readLengthSlicePacked(buf, pos, limit, 0)
                    val start = (packed ushr 32).toInt()
                    val end = packed.toInt()
                    validateMessageSlice(buf, start, end - start, depth + 1, maxNestingDepth, maxCollectionElements)
                    end
                }
                WireType.WIRE_ARRAY -> {
                    if (depth + 1 > maxNestingDepth) {
                        throw OmniBufException("omnibuf: WireArray exceeds MaxNestingDepth")
                    }
                    val packed = PrefixVarint.readLengthSlicePacked(buf, pos, limit, 2)
                    val start = (packed ushr 32).toInt()
                    val end = packed.toInt()
                    val hdr = parseArrayHeader(buf, start, end, maxCollectionElements)
                    validateArrayPayloadRaw(
                        buf, hdr.elemWireType, hdr.count, hdr.payloadStart, end,
                        depth + 1, maxNestingDepth, maxCollectionElements
                    )
                    end
                }
                WireType.WIRE_MAP -> {
                    if (depth + 1 > maxNestingDepth) {
                        throw OmniBufException("omnibuf: WireMap exceeds MaxNestingDepth")
                    }
                    val packed = PrefixVarint.readLengthSlicePacked(buf, pos, limit, 3)
                    val start = (packed ushr 32).toInt()
                    val end = packed.toInt()
                    val hdr = parseMapHeader(buf, start, end, maxCollectionElements)
                    var p = hdr.payloadStart
                    for (i in 0 until hdr.count) {
                        p = validateContainerEntry(
                            buf, p, hdr.payloadEnd, hdr.keyWireType,
                            depth + 1, maxNestingDepth, maxCollectionElements
                        )
                        p = validateContainerEntry(
                            buf, p, hdr.payloadEnd, hdr.valWireType,
                            depth + 1, maxNestingDepth, maxCollectionElements
                        )
                    }
                    if (p != hdr.payloadEnd) {
                        throw OmniBufException("omnibuf: WireMap has trailing payload bytes")
                    }
                    end
                }
                WireType.WIRE_EXTENDED -> PrefixVarint.readLengthSlicePacked(buf, pos, limit, 1).toInt()
                else -> throw OmniBufException("omnibuf: invalid wire type: $wireType")
            }
        }

        private fun validateArrayPayloadRaw(
            buf: ByteArray,
            elemWT: Int,
            count: Int,
            start: Int,
            end: Int,
            arrayDepth: Int,
            maxNestingDepth: Int,
            maxCollectionElements: Int,
        ) {
            if (elemWT == WireType.WIRE_BOOL_FALSE) {
                for (i in 0 until count) {
                    val b = buf[start + i].toInt() and 0xFF
                    if (b > 1) throw OmniBufException("omnibuf: invalid boolean byte in WireArray: $b")
                }
                return
            }
            if (WireType.fixedElementWidth(elemWT) > 0) return
            var p = start
            for (i in 0 until count) {
                p = validateContainerEntry(buf, p, end, elemWT, arrayDepth, maxNestingDepth, maxCollectionElements)
            }
            if (p != end) throw OmniBufException("omnibuf: WireArray has trailing payload bytes")
        }

        private fun validateContainerEntry(
            buf: ByteArray,
            pos: Int,
            limit: Int,
            wt: Int,
            depth: Int,
            maxNestingDepth: Int,
            maxCollectionElements: Int,
        ): Int {
            if (wt == WireType.WIRE_BOOL_FALSE) {
                if (pos >= limit) throw OmniBufException("omnibuf: truncated boolean in container")
                val b = buf[pos].toInt() and 0xFF
                if (b > 1) throw OmniBufException("omnibuf: invalid boolean byte in container: $b")
                return pos + 1
            }
            return validateValue(buf, pos, limit, wt, depth, maxNestingDepth, maxCollectionElements)
        }

        public fun validateMessage(
            buf: ByteArray,
            offset: Int = 0,
            length: Int = buf.size - offset,
            depth: Int = 0,
            options: UnmarshalOptions = UnmarshalOptions.DEFAULT,
        ) {
            if (offset < 0 || length < 0 || length > buf.size - offset) {
                throw OmniBufException("omnibuf: packet slice out of bounds")
            }
            if (length > options.maxMessageBytes) {
                throw OmniBufException(
                    "omnibuf: packet length $length exceeds maxMessageBytes (${options.maxMessageBytes})"
                )
            }
            validateMessageSlice(buf, offset, length, depth, options.maxNestingDepth, options.maxCollectionElements)
        }

        public fun validateMessage(
            buf: ByteArray,
            offset: Int,
            length: Int,
            depth: Int,
            maxNestingDepth: Int,
            maxCollectionElements: Int,
        ) {
            if (offset < 0 || length < 0 || length > buf.size - offset) {
                throw OmniBufException("omnibuf: packet slice out of bounds")
            }
            validateMessageSlice(buf, offset, length, depth, maxNestingDepth, maxCollectionElements)
        }

        private fun validateMessageSlice(
            buf: ByteArray,
            offset: Int,
            length: Int,
            depth: Int,
            maxNestingDepth: Int,
            maxCollectionElements: Int,
        ) {
            if (depth > maxNestingDepth) {
                throw OmniBufException("omnibuf: nesting depth $depth exceeds MaxNestingDepth ($maxNestingDepth)")
            }
            var pos = offset
            val end = offset + length
            while (pos < end) {
                val tagDec = PrefixVarint.decode(buf, pos, end)
                val tag = tagDec.value
                val fnum = tag ushr 4
                if (fnum.toULong() > WireType.MAX_FIELD_NUMBER.toULong()) {
                    throw OmniBufException("omnibuf: field number out of range: ${fnum.toULong()}")
                }
                pos += tagDec.bytesRead
                val wt = (tag and 0x0FL).toInt()
                if (fnum == 0L) {
                    if (wt != WireType.WIRE_SUB_MSG) {
                        throw OmniBufException("omnibuf: Field #0 requires WireSubMsg")
                    }
                    val packed = PrefixVarint.readLengthSlicePacked(buf, pos, end, 0)
                    val start = (packed ushr 32).toInt()
                    val subEnd = packed.toInt()
                    SchemaMeta.decode(buf, start, subEnd - start, depth + 1, maxNestingDepth, maxCollectionElements)
                    pos = subEnd
                } else {
                    pos = validateValue(buf, pos, end, wt, depth, maxNestingDepth, maxCollectionElements)
                }
            }
        }
    }
}
