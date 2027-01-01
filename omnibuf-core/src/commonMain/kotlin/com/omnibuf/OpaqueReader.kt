package com.omnibuf

/**
 * Zero-copy O(1)-header-hop field locators and lazy readers used by `Opaque*` view types.
 */
public object OpaqueReader {
    public data class LocatedField(
        val valueOffset: Int,
        val valueEnd: Int,
        val wireType: Int,
        val found: Boolean,
    ) {
        public companion object {
            public val NOT_FOUND: LocatedField = LocatedField(0, 0, 0, false)
        }
    }

    private val EMPTY_BYTES = ByteArray(0)

    public fun checkSliceBounds(packet: ByteArray, offset: Int, length: Int) {
        if (offset < 0 || length < 0 || length > packet.size - offset) {
            throw OmniBufException("omnibuf: packet slice out of bounds")
        }
    }

    internal fun decodeWideTag(packet: ByteArray, pos: Int, end: Int): Long {
        val b0 = packet[pos].toInt() and 0xFF
        val tag: Long
        val tn: Int
        when (b0.countTrailingZeroBits()) {
            2 -> {
                if (end - pos < 4) return -1L
                tn = 4
                tag = (PrefixVarint.getIntLE(packet, pos).toLong() and 0xFFFF_FFFFL) ushr 3
            }
            32 -> {
                if (end - pos < 9) return -1L
                tn = 9
                tag = PrefixVarint.getLongLE(packet, pos + 1)
            }
            else -> return -1L
        }
        val fnum = tag ushr 4
        if (fnum.toULong() > WireType.MAX_FIELD_NUMBER.toULong()) return -1L
        return (tn.toLong() shl 33) or (tag and 0x1_FFFF_FFFFL)
    }

    internal fun skipValidatedHeader(packet: ByteArray, pos: Int, end: Int, wt: Int): Int =
        when (wt) {
            WireType.WIRE_UINT, WireType.WIRE_SINT -> PrefixVarint.skipVarint(packet, pos, end)
            WireType.WIRE_BOOL_FALSE, WireType.WIRE_BOOL_TRUE -> if (pos <= end) pos else -1
            WireType.WIRE_FIXED32, WireType.WIRE_SFIXED32, WireType.WIRE_FLOAT32 ->
                if (end - pos >= 4) pos + 4 else -1
            WireType.WIRE_FIXED64, WireType.WIRE_SFIXED64, WireType.WIRE_FLOAT64 ->
                if (end - pos >= 8) pos + 8 else -1
            WireType.WIRE_STRING, WireType.WIRE_BYTES, WireType.WIRE_SUB_MSG -> {
                val packed = PrefixVarint.tryReadLengthSlicePacked(packet, pos, end, 0)
                if (packed < 0L) -1 else packed.toInt()
            }
            WireType.WIRE_ARRAY -> {
                val packed = PrefixVarint.tryReadLengthSlicePacked(packet, pos, end, 2)
                if (packed < 0L) {
                    -1
                } else {
                    val bodyStart = (packed ushr 32).toInt()
                    val bodyEnd = packed.toInt()
                    if (WireDecoder.isValidArrayHeader(packet, bodyStart, bodyEnd)) bodyEnd else -1
                }
            }
            WireType.WIRE_MAP -> {
                val packed = PrefixVarint.tryReadLengthSlicePacked(packet, pos, end, 3)
                if (packed < 0L) {
                    -1
                } else {
                    val bodyStart = (packed ushr 32).toInt()
                    val bodyEnd = packed.toInt()
                    if (WireDecoder.isValidMapHeader(packet, bodyStart, bodyEnd)) bodyEnd else -1
                }
            }
            WireType.WIRE_EXTENDED -> {
                val packed = PrefixVarint.tryReadLengthSlicePacked(packet, pos, end, 1)
                if (packed < 0L) -1 else packed.toInt()
            }
            else -> -1
        }

    internal fun validateField0(packet: ByteArray, pos: Int, end: Int, wt: Int): Int {
        if (wt != WireType.WIRE_SUB_MSG) {
            throw OmniBufException("omnibuf: Field #0 requires WireSubMsg")
        }
        val packed = PrefixVarint.readLengthSlicePacked(packet, pos, end, 0)
        val start = (packed ushr 32).toInt()
        val subEnd = packed.toInt()
        SchemaMeta.decode(
            packet,
            start,
            subEnd - start,
            1,
            WireDecoder.MAX_CONTAINER_DEPTH,
            UnmarshalOptions.DEFAULT_MAX_COLLECTION_ELEMENTS,
        )
        return subEnd
    }

    internal fun validateTopLevelHeaders(packet: ByteArray, offset: Int, end: Int) {
        var pos = offset
        while (pos < end) {
            val fnum: Int
            val wt: Int
            val b0 = packet[pos].toInt() and 0xFF
            if ((b0 and 1) != 0) {
                val tag = b0 ushr 1
                fnum = tag ushr 4
                wt = tag and 0x0F
                pos += 1
            } else if ((b0 and 2) != 0) {
                if (end - pos < 2) throw OmniBufException("omnibuf: truncated 2-byte tag in packet")
                val tag = PrefixVarint.getUShortLE(packet, pos) ushr 2
                fnum = tag ushr 4
                wt = tag and 0x0F
                pos += 2
            } else {
                val tagPacked = decodeWideTag(packet, pos, end)
                if (tagPacked < 0L) throw OmniBufException("omnibuf: malformed or truncated tag in packet")
                pos += (tagPacked ushr 33).toInt()
                fnum = ((tagPacked ushr 4) and 0x1FFF_FFFFL).toInt()
                wt = (tagPacked and 0x0FL).toInt()
            }
            if (fnum == 0) {
                pos = validateField0(packet, pos, end, wt)
                continue
            }
            val nextPos = skipValidatedHeader(packet, pos, end, wt)
            if (nextPos < 0) throw OmniBufException("omnibuf: malformed or truncated field payload in packet")
            pos = nextPos
        }
    }

    /**
     * Scans all top-level field headers in `packet[offset until offset + length]` in O(1) per header
     * and returns the last occurrence matching [targetField] and [wireMask].
     */
    public fun locateField(
        packet: ByteArray,
        offset: Int,
        length: Int,
        targetField: Int,
        wireMask: Int,
    ): LocatedField {
        checkSliceBounds(packet, offset, length)
        var pos = offset
        val end = offset + length
        var lastValStart = -1
        var lastValEnd = -1
        var lastWT = 0

        while (pos < end) {
            val fnum: Int
            val wt: Int
            val b0 = packet[pos].toInt() and 0xFF
            if ((b0 and 1) != 0) {
                val tag = b0 ushr 1
                fnum = tag ushr 4
                wt = tag and 0x0F
                pos += 1
            } else if ((b0 and 2) != 0) {
                if (end - pos < 2) throw OmniBufException("omnibuf: truncated 2-byte tag in packet")
                val tag = PrefixVarint.getUShortLE(packet, pos) ushr 2
                fnum = tag ushr 4
                wt = tag and 0x0F
                pos += 2
            } else {
                val tagPacked = decodeWideTag(packet, pos, end)
                if (tagPacked < 0L) throw OmniBufException("omnibuf: malformed or truncated tag in packet")
                pos += (tagPacked ushr 33).toInt()
                fnum = ((tagPacked ushr 4) and 0x1FFF_FFFFL).toInt()
                wt = (tagPacked and 0x0FL).toInt()
            }
            if (fnum == 0) {
                pos = validateField0(packet, pos, end, wt)
                continue
            }
            val valStart = pos
            val nextPos = skipValidatedHeader(packet, pos, end, wt)
            if (nextPos < 0) throw OmniBufException("omnibuf: malformed or truncated field payload in packet")
            if (fnum == targetField && ((wireMask ushr wt) and 1) != 0) {
                lastValStart = valStart
                lastValEnd = nextPos
                lastWT = wt
            }
            pos = nextPos
        }

        return if (lastValStart < 0) {
            LocatedField.NOT_FOUND
        } else {
            LocatedField(lastValStart, lastValEnd, lastWT, true)
        }
    }

    public fun hasField(
        packet: ByteArray,
        offset: Int,
        length: Int,
        targetField: Int,
        wireMask: Int,
    ): Boolean = locateField(packet, offset, length, targetField, wireMask).found

    /**
     * Scans `packet[offset until offset + length]` and returns the field number of the last
     * active member in a `oneof` group (matching its expected wire mask), or `0` if none is set.
     */
    public fun findOneofCase(
        packet: ByteArray,
        offset: Int,
        length: Int,
        memberNumbers: IntArray,
        memberWireMasks: IntArray,
    ): Int {
        checkSliceBounds(packet, offset, length)
        var pos = offset
        val end = offset + length
        var active = 0

        while (pos < end) {
            val fnum: Int
            val wt: Int
            val b0 = packet[pos].toInt() and 0xFF
            if ((b0 and 1) != 0) {
                val tag = b0 ushr 1
                fnum = tag ushr 4
                wt = tag and 0x0F
                pos += 1
            } else if ((b0 and 2) != 0) {
                if (end - pos < 2) throw OmniBufException("omnibuf: truncated 2-byte tag in packet")
                val tag = PrefixVarint.getUShortLE(packet, pos) ushr 2
                fnum = tag ushr 4
                wt = tag and 0x0F
                pos += 2
            } else {
                val tagPacked = decodeWideTag(packet, pos, end)
                if (tagPacked < 0L) throw OmniBufException("omnibuf: malformed or truncated tag in packet")
                pos += (tagPacked ushr 33).toInt()
                fnum = ((tagPacked ushr 4) and 0x1FFF_FFFFL).toInt()
                wt = (tagPacked and 0x0FL).toInt()
            }
            if (fnum == 0) {
                pos = validateField0(packet, pos, end, wt)
                continue
            }
            val nextPos = skipValidatedHeader(packet, pos, end, wt)
            if (nextPos < 0) throw OmniBufException("omnibuf: malformed or truncated field payload in packet")
            for (i in memberNumbers.indices) {
                if (memberNumbers[i] == fnum && ((memberWireMasks[i] ushr wt) and 1) != 0) {
                    active = fnum
                    break
                }
            }
            pos = nextPos
        }
        return active
    }

    // ========================================================================
    // Lazy Scalar Readers
    // ========================================================================

    public fun readUint64(
        packet: ByteArray,
        offset: Int,
        length: Int,
        fieldNum: Int,
        defaultValue: Long = 0L,
    ): Long {
        val loc = locateField(packet, offset, length, fieldNum, 1 shl WireType.WIRE_UINT)
        if (!loc.found) return defaultValue
        return PrefixVarint.decodeValueOrZero(packet, loc.valueOffset, loc.valueEnd)
    }

    public fun readUint32(
        packet: ByteArray,
        offset: Int,
        length: Int,
        fieldNum: Int,
        defaultValue: Int = 0,
    ): Int {
        val loc = locateField(packet, offset, length, fieldNum, 1 shl WireType.WIRE_UINT)
        if (!loc.found) return defaultValue
        return PrefixVarint.decodeValueOrZero(packet, loc.valueOffset, loc.valueEnd).toInt()
    }

    public fun readSint64(
        packet: ByteArray,
        offset: Int,
        length: Int,
        fieldNum: Int,
        defaultValue: Long = 0L,
    ): Long {
        val loc = locateField(packet, offset, length, fieldNum, 1 shl WireType.WIRE_SINT)
        if (!loc.found) return defaultValue
        return PrefixVarint.decodeZigZag64(PrefixVarint.decodeValueOrZero(packet, loc.valueOffset, loc.valueEnd))
    }

    public fun readSint32(
        packet: ByteArray,
        offset: Int,
        length: Int,
        fieldNum: Int,
        defaultValue: Int = 0,
    ): Int {
        val loc = locateField(packet, offset, length, fieldNum, 1 shl WireType.WIRE_SINT)
        if (!loc.found) return defaultValue
        return PrefixVarint.decodeZigZag32(PrefixVarint.decodeValueOrZero(packet, loc.valueOffset, loc.valueEnd))
    }

    public fun readBool(
        packet: ByteArray,
        offset: Int,
        length: Int,
        fieldNum: Int,
        defaultValue: Boolean = false,
    ): Boolean {
        val loc = locateField(
            packet, offset, length, fieldNum,
            (1 shl WireType.WIRE_BOOL_FALSE) or (1 shl WireType.WIRE_BOOL_TRUE)
        )
        if (!loc.found) return defaultValue
        return loc.wireType == WireType.WIRE_BOOL_TRUE
    }

    public fun readFixed32(
        packet: ByteArray,
        offset: Int,
        length: Int,
        fieldNum: Int,
        defaultValue: Int = 0,
    ): Int {
        val loc = locateField(packet, offset, length, fieldNum, 1 shl WireType.WIRE_FIXED32)
        if (!loc.found || loc.valueEnd - loc.valueOffset < 4) return defaultValue
        return PrefixVarint.getIntLE(packet, loc.valueOffset)
    }

    public fun readSfixed32(
        packet: ByteArray,
        offset: Int,
        length: Int,
        fieldNum: Int,
        defaultValue: Int = 0,
    ): Int {
        val loc = locateField(packet, offset, length, fieldNum, 1 shl WireType.WIRE_SFIXED32)
        if (!loc.found || loc.valueEnd - loc.valueOffset < 4) return defaultValue
        return PrefixVarint.getIntLE(packet, loc.valueOffset)
    }

    public fun readFixed64(
        packet: ByteArray,
        offset: Int,
        length: Int,
        fieldNum: Int,
        defaultValue: Long = 0L,
    ): Long {
        val loc = locateField(packet, offset, length, fieldNum, 1 shl WireType.WIRE_FIXED64)
        if (!loc.found || loc.valueEnd - loc.valueOffset < 8) return defaultValue
        return PrefixVarint.getLongLE(packet, loc.valueOffset)
    }

    public fun readSfixed64(
        packet: ByteArray,
        offset: Int,
        length: Int,
        fieldNum: Int,
        defaultValue: Long = 0L,
    ): Long {
        val loc = locateField(packet, offset, length, fieldNum, 1 shl WireType.WIRE_SFIXED64)
        if (!loc.found || loc.valueEnd - loc.valueOffset < 8) return defaultValue
        return PrefixVarint.getLongLE(packet, loc.valueOffset)
    }

    public fun readFloat32(
        packet: ByteArray,
        offset: Int,
        length: Int,
        fieldNum: Int,
        defaultValue: Float = 0.0f,
    ): Float {
        val loc = locateField(packet, offset, length, fieldNum, 1 shl WireType.WIRE_FLOAT32)
        if (!loc.found || loc.valueEnd - loc.valueOffset < 4) return defaultValue
        return Float.fromBits(PrefixVarint.getIntLE(packet, loc.valueOffset))
    }

    public fun readFloat64(
        packet: ByteArray,
        offset: Int,
        length: Int,
        fieldNum: Int,
        defaultValue: Double = 0.0,
    ): Double {
        val loc = locateField(packet, offset, length, fieldNum, 1 shl WireType.WIRE_FLOAT64)
        if (!loc.found || loc.valueEnd - loc.valueOffset < 8) return defaultValue
        return Double.fromBits(PrefixVarint.getLongLE(packet, loc.valueOffset))
    }

    public fun readString(
        packet: ByteArray,
        offset: Int,
        length: Int,
        fieldNum: Int,
        defaultValue: String = "",
    ): String {
        val loc = locateField(packet, offset, length, fieldNum, 1 shl WireType.WIRE_STRING)
        if (!loc.found) return defaultValue
        val packed = PrefixVarint.readLengthSlicePacked(packet, loc.valueOffset, loc.valueEnd, 0)
        val start = (packed ushr 32).toInt()
        val end = packed.toInt()
        return Utf8Codec.decodeStrict(packet, start, end - start)
    }

    public fun readBytes(
        packet: ByteArray,
        offset: Int,
        length: Int,
        fieldNum: Int,
        defaultValue: ByteArray = EMPTY_BYTES,
    ): ByteArray {
        val loc = locateField(packet, offset, length, fieldNum, 1 shl WireType.WIRE_BYTES)
        if (!loc.found) return if (defaultValue.isEmpty()) EMPTY_BYTES else defaultValue.copyOf()
        val packed = PrefixVarint.readLengthSlicePacked(packet, loc.valueOffset, loc.valueEnd, 0)
        val start = (packed ushr 32).toInt()
        val end = packed.toInt()
        return if (start == end) EMPTY_BYTES else packet.copyOfRange(start, end)
    }

    // ========================================================================
    // Lazy Merged Submessage, Array & Map Readers
    // ========================================================================

    public fun collectContainerBodies(
        packet: ByteArray,
        offset: Int,
        length: Int,
        fieldNum: Int,
        expectedWireType: Int,
    ): List<WireDecoder.Slice> {
        checkSliceBounds(packet, offset, length)
        val slices = ArrayList<WireDecoder.Slice>()
        var pos = offset
        val end = offset + length
        val minLen = when (expectedWireType) {
            WireType.WIRE_ARRAY -> 2
            WireType.WIRE_MAP -> 3
            else -> 0
        }
        while (pos < end) {
            val fnum: Int
            val wt: Int
            val b0 = packet[pos].toInt() and 0xFF
            if ((b0 and 1) != 0) {
                val tag = b0 ushr 1
                fnum = tag ushr 4
                wt = tag and 0x0F
                pos += 1
            } else if ((b0 and 2) != 0) {
                if (end - pos < 2) throw OmniBufException("omnibuf: truncated 2-byte tag in packet")
                val tag = PrefixVarint.getUShortLE(packet, pos) ushr 2
                fnum = tag ushr 4
                wt = tag and 0x0F
                pos += 2
            } else {
                val tagPacked = decodeWideTag(packet, pos, end)
                if (tagPacked < 0L) throw OmniBufException("omnibuf: malformed or truncated tag in packet")
                pos += (tagPacked ushr 33).toInt()
                fnum = ((tagPacked ushr 4) and 0x1FFF_FFFFL).toInt()
                wt = (tagPacked and 0x0FL).toInt()
            }
            if (fnum == 0) {
                pos = validateField0(packet, pos, end, wt)
                continue
            }
            if (fnum == fieldNum && wt == expectedWireType) {
                val s = WireDecoder.readLengthSlice(packet, pos, end, minLen)
                slices.add(s)
                pos = s.end
            } else {
                val nextPos = skipValidatedHeader(packet, pos, end, wt)
                if (nextPos < 0) throw OmniBufException("omnibuf: malformed or truncated field payload in packet")
                pos = nextPos
            }
        }
        return slices
    }

    public fun <T> readSubMsg(
        packet: ByteArray,
        offset: Int,
        length: Int,
        fieldNum: Int,
        factory: (ByteArray, Int, Int) -> T,
    ): T? {
        val bodies = collectContainerBodies(packet, offset, length, fieldNum, WireType.WIRE_SUB_MSG)
        return buildSubMsgFromSlices(packet, bodies, factory)
    }

    /**
     * Reads a `oneof` submessage member, clearing any prior occurrences of [fieldNum] whenever
     * another sibling member of the same `oneof` appears earlier in the packet.
     */
    public fun <T> readOneofSubMsg(
        packet: ByteArray,
        offset: Int,
        length: Int,
        fieldNum: Int,
        memberNumbers: IntArray,
        memberWireMasks: IntArray,
        factory: (ByteArray, Int, Int) -> T,
    ): T? {
        checkSliceBounds(packet, offset, length)
        val bodies = ArrayList<WireDecoder.Slice>()
        var pos = offset
        val end = offset + length

        while (pos < end) {
            val fnum: Int
            val wt: Int
            val b0 = packet[pos].toInt() and 0xFF
            if ((b0 and 1) != 0) {
                val tag = b0 ushr 1
                fnum = tag ushr 4
                wt = tag and 0x0F
                pos += 1
            } else if ((b0 and 2) != 0) {
                if (end - pos < 2) throw OmniBufException("omnibuf: truncated 2-byte tag in packet")
                val tag = PrefixVarint.getUShortLE(packet, pos) ushr 2
                fnum = tag ushr 4
                wt = tag and 0x0F
                pos += 2
            } else {
                val tagPacked = decodeWideTag(packet, pos, end)
                if (tagPacked < 0L) throw OmniBufException("omnibuf: malformed or truncated tag in packet")
                pos += (tagPacked ushr 33).toInt()
                fnum = ((tagPacked ushr 4) and 0x1FFF_FFFFL).toInt()
                wt = (tagPacked and 0x0FL).toInt()
            }
            if (fnum == 0) {
                pos = validateField0(packet, pos, end, wt)
                continue
            }
            var matchedMember = false
            for (i in memberNumbers.indices) {
                if (memberNumbers[i] == fnum && ((memberWireMasks[i] ushr wt) and 1) != 0) {
                    matchedMember = true
                    break
                }
            }
            if (fnum == fieldNum && wt == WireType.WIRE_SUB_MSG) {
                val s = WireDecoder.readLengthSlice(packet, pos, end, 0)
                bodies.add(s)
                pos = s.end
            } else {
                if (matchedMember) {
                    bodies.clear()
                }
                val nextPos = skipValidatedHeader(packet, pos, end, wt)
                if (nextPos < 0) throw OmniBufException("omnibuf: malformed or truncated field payload in packet")
                pos = nextPos
            }
        }
        return buildSubMsgFromSlices(packet, bodies, factory)
    }

    private fun <T> buildSubMsgFromSlices(
        packet: ByteArray,
        bodies: List<WireDecoder.Slice>,
        factory: (ByteArray, Int, Int) -> T,
    ): T? {
        if (bodies.isEmpty()) return null
        if (bodies.size == 1) {
            val s = bodies[0]
            return factory(packet, s.offset, s.length)
        }
        var total = 0L
        for (s in bodies) {
            validateTopLevelHeaders(packet, s.offset, s.end)
            total += s.length
            if (total > UnmarshalOptions.DEFAULT_MAX_MESSAGE_BYTES) {
                throw OmniBufException("omnibuf: merged sub-message exceeds maxMessageBytes")
            }
        }
        val merged = ByteArray(total.toInt())
        var dst = 0
        for (s in bodies) {
            if (s.length > 0) {
                packet.copyInto(merged, dst, s.offset, s.end)
                dst += s.length
            }
        }
        return factory(merged, 0, merged.size)
    }

    public fun <T> readArray(
        packet: ByteArray,
        offset: Int,
        length: Int,
        fieldNum: Int,
        expectedElemWT: Int,
        elemReader: (WireDecoder) -> T,
        maxCollectionElements: Int = UnmarshalOptions.DEFAULT_MAX_COLLECTION_ELEMENTS,
    ): List<T> {
        val bodies = collectContainerBodies(packet, offset, length, fieldNum, WireType.WIRE_ARRAY)
        if (bodies.isEmpty()) return emptyList()
        val out = ArrayList<T>()
        val opts = UnmarshalOptions(
            maxMessageBytes = maxOf(UnmarshalOptions.DEFAULT_MAX_MESSAGE_BYTES, length),
            maxCollectionElements = maxCollectionElements,
            maxNestingDepth = UnmarshalOptions.DEFAULT_MAX_NESTING_DEPTH,
        )
        val dec = WireDecoder(packet, offset, length, opts)
        for (body in bodies) {
            val hdr = WireDecoder.parseArrayHeader(packet, body.offset, body.end, maxCollectionElements)
            if (hdr.elemWireType != expectedElemWT) {
                throw OmniBufException(
                    "omnibuf: WireArray element type mismatch: expected ${WireType.nameOf(expectedElemWT)}, got ${WireType.nameOf(hdr.elemWireType)}"
                )
            }
            if (out.size.toLong() + hdr.count.toLong() > maxCollectionElements.toLong()) {
                throw OmniBufException("omnibuf: accumulated WireArray count exceeds maxCollectionElements")
            }
            val saved = dec.setSlice(hdr.payloadStart, hdr.payloadEnd)
            for (i in 0 until hdr.count) {
                out.add(elemReader(dec))
            }
            dec.endContainer(saved)
        }
        return out
    }

    public fun <K, V> readMap(
        packet: ByteArray,
        offset: Int,
        length: Int,
        fieldNum: Int,
        expectedKeyWT: Int,
        expectedValWT: Int,
        keyReader: (WireDecoder) -> K,
        valReader: (WireDecoder) -> V,
        maxCollectionElements: Int = UnmarshalOptions.DEFAULT_MAX_COLLECTION_ELEMENTS,
    ): Map<K, V> {
        val bodies = collectContainerBodies(packet, offset, length, fieldNum, WireType.WIRE_MAP)
        if (bodies.isEmpty()) return emptyMap()
        val out = LinkedHashMap<K, V>()
        val opts = UnmarshalOptions(
            maxMessageBytes = maxOf(UnmarshalOptions.DEFAULT_MAX_MESSAGE_BYTES, length),
            maxCollectionElements = maxCollectionElements,
            maxNestingDepth = UnmarshalOptions.DEFAULT_MAX_NESTING_DEPTH,
        )
        val dec = WireDecoder(packet, offset, length, opts)
        for (body in bodies) {
            val hdr = WireDecoder.parseMapHeader(packet, body.offset, body.end, maxCollectionElements)
            if (hdr.keyWireType != expectedKeyWT || hdr.valWireType != expectedValWT) {
                throw OmniBufException(
                    "omnibuf: WireMap type mismatch: expected ${WireType.nameOf(expectedKeyWT)}->${WireType.nameOf(expectedValWT)}, " +
                        "got ${WireType.nameOf(hdr.keyWireType)}->${WireType.nameOf(hdr.valWireType)}"
                )
            }
            val saved = dec.setSlice(hdr.payloadStart, hdr.payloadEnd)
            for (i in 0 until hdr.count) {
                val k = keyReader(dec)
                val v = valReader(dec)
                if (!out.containsKey(k) && out.size >= maxCollectionElements) {
                    throw OmniBufException("omnibuf: accumulated WireMap count exceeds maxCollectionElements")
                }
                out[k] = v
            }
            dec.endContainer(saved)
        }
        return out
    }
}
