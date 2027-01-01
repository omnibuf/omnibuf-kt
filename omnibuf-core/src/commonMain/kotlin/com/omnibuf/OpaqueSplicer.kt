package com.omnibuf

/**
 * In-place wire splicing primitives preserving unmutated and unknown fields verbatim,
 * deduplicating repeated tags, stripping cleared/oneof-sibling fields, and safely detaching
 * aliased destination buffers.
 */
public object OpaqueSplicer {
    private val EMPTY_BYTES = ByteArray(0)

    /**
     * Splices fields marked in [dirtyMask] (for field numbers `1..63`) into
     * `packet[offset until offset + length]`.
     */
    public fun spliceFields(
        packet: ByteArray,
        offset: Int = 0,
        length: Int = packet.size - offset,
        dirtyMask: Long,
        maxField: Int,
        appendDirty: (WireEncoder, Int) -> Unit,
        target: WireEncoder? = null,
    ): ByteArray {
        OpaqueReader.checkSliceBounds(packet, offset, length)
        if (target == null) {
            if (dirtyMask == 0L) {
                OpaqueReader.validateTopLevelHeaders(packet, offset, offset + length)
                if (length == 0) return EMPTY_BYTES
                return if (offset == 0 && length == packet.size) packet.copyOf() else packet.copyOfRange(offset, offset + length)
            }
            val enc = WireEncoder(maxOf(64, length + 64))
            return spliceFieldsInto(packet, offset, length, dirtyMask, maxField, appendDirty, enc)
        }
        if (dirtyMask == 0L) {
            OpaqueReader.validateTopLevelHeaders(packet, offset, offset + length)
            target.detachIfAliased(packet, offset, length)
            target.writeRawBytes(packet, offset, length)
            return target.toByteArray()
        }
        target.detachIfAliased(packet, offset, length)
        return spliceFieldsInto(packet, offset, length, dirtyMask, maxField, appendDirty, target)
    }

    /**
     * Splices arbitrary dirty field numbers in [dirtyFields] into `packet[offset until offset + length]`.
     */
    public fun spliceFields(
        packet: ByteArray,
        offset: Int = 0,
        length: Int = packet.size - offset,
        dirtyFields: Set<Int>,
        appendDirty: (WireEncoder, Int) -> Unit,
        target: WireEncoder? = null,
    ): ByteArray {
        OpaqueReader.checkSliceBounds(packet, offset, length)
        if (target == null) {
            if (dirtyFields.isEmpty()) {
                OpaqueReader.validateTopLevelHeaders(packet, offset, offset + length)
                if (length == 0) return EMPTY_BYTES
                return if (offset == 0 && length == packet.size) packet.copyOf() else packet.copyOfRange(offset, offset + length)
            }
            val enc = WireEncoder(maxOf(64, length + 64))
            return spliceFieldsIntoSet(packet, offset, length, dirtyFields, appendDirty, enc)
        }
        if (dirtyFields.isEmpty()) {
            OpaqueReader.validateTopLevelHeaders(packet, offset, offset + length)
            target.detachIfAliased(packet, offset, length)
            target.writeRawBytes(packet, offset, length)
            return target.toByteArray()
        }
        target.detachIfAliased(packet, offset, length)
        return spliceFieldsIntoSet(packet, offset, length, dirtyFields, appendDirty, target)
    }

    /**
     * Deeply validates wire framing, depth, Field #0, and UTF-8 across the entire source packet
     * before splicing fields marked in [dirtyMask].
     */
    public fun spliceFieldsValidated(
        packet: ByteArray,
        offset: Int = 0,
        length: Int = packet.size - offset,
        dirtyMask: Long,
        maxField: Int,
        appendDirty: (WireEncoder, Int) -> Unit,
        target: WireEncoder? = null,
    ): ByteArray {
        OpaqueReader.checkSliceBounds(packet, offset, length)
        WireDecoder.validateMessage(packet, offset, length, 0)
        return spliceFields(packet, offset, length, dirtyMask, maxField, appendDirty, target)
    }

    /**
     * Deeply validates wire framing, depth, Field #0, and UTF-8 across the entire source packet
     * before splicing fields in [dirtyFields].
     */
    public fun spliceFieldsValidated(
        packet: ByteArray,
        offset: Int = 0,
        length: Int = packet.size - offset,
        dirtyFields: Set<Int>,
        appendDirty: (WireEncoder, Int) -> Unit,
        target: WireEncoder? = null,
    ): ByteArray {
        OpaqueReader.checkSliceBounds(packet, offset, length)
        WireDecoder.validateMessage(packet, offset, length, 0)
        return spliceFields(packet, offset, length, dirtyFields, appendDirty, target)
    }

    private fun spliceFieldsInto(
        packet: ByteArray,
        offset: Int,
        length: Int,
        dirtyMask: Long,
        maxField: Int,
        appendDirty: (WireEncoder, Int) -> Unit,
        enc: WireEncoder,
    ): ByteArray {
        var pos = offset
        val end = offset + length
        var cleanStart = offset
        var emitted = 0L

        while (pos < end) {
            val fieldStart = pos
            val fnum: Int
            val wt: Int
            val b0 = packet[pos].toInt() and 0xFF
            if ((b0 and 1) != 0) {
                val tag = b0 ushr 1
                fnum = tag ushr 4
                wt = tag and 0x0F
                pos += 1
            } else if ((b0 and 2) != 0) {
                if (end - pos < 2) throw OmniBufException("omnibuf: truncated 2-byte tag in spliceFields")
                val tag = PrefixVarint.getUShortLE(packet, pos) ushr 2
                fnum = tag ushr 4
                wt = tag and 0x0F
                pos += 2
            } else {
                val tagPacked = OpaqueReader.decodeWideTag(packet, pos, end)
                if (tagPacked < 0L) throw OmniBufException("omnibuf: malformed or truncated tag in spliceFields")
                pos += (tagPacked ushr 33).toInt()
                fnum = ((tagPacked ushr 4) and 0x1FFF_FFFFL).toInt()
                wt = (tagPacked and 0x0FL).toInt()
            }

            val nextPos = if (fnum == 0) {
                OpaqueReader.validateField0(packet, pos, end, wt)
            } else {
                val np = OpaqueReader.skipValidatedHeader(packet, pos, end, wt)
                if (np < 0) throw OmniBufException("omnibuf: malformed or truncated field payload in spliceFields")
                np
            }
            pos = nextPos
            val fieldEnd = pos

            val bit = if (fnum in 1..63) (1L shl fnum) else 0L
            if ((dirtyMask and bit) != 0L) {
                if (cleanStart < fieldStart) {
                    enc.writeRawBytes(packet, cleanStart, fieldStart - cleanStart)
                }
                if ((emitted and bit) == 0L) {
                    appendDirty(enc, fnum)
                    emitted = emitted or bit
                }
                cleanStart = fieldEnd
            } else {
                emitted = emitted or bit
            }
        }

        if (cleanStart < end) {
            enc.writeRawBytes(packet, cleanStart, end - cleanStart)
        }

        var rem = dirtyMask and emitted.inv()
        if (rem != 0L) {
            val lim = minOf(maxField, 63)
            while (rem != 0L) {
                val fnum = rem.countTrailingZeroBits()
                if (fnum > lim) break
                if (fnum > 0) {
                    appendDirty(enc, fnum)
                }
                rem = rem and (rem - 1L)
            }
        }

        return enc.toByteArray()
    }

    private fun spliceFieldsIntoSet(
        packet: ByteArray,
        offset: Int,
        length: Int,
        dirtyFields: Set<Int>,
        appendDirty: (WireEncoder, Int) -> Unit,
        enc: WireEncoder,
    ): ByteArray {
        var pos = offset
        val end = offset + length
        var cleanStart = offset
        val emitted = HashSet<Int>(dirtyFields.size * 2)

        while (pos < end) {
            val fieldStart = pos
            val fnum: Int
            val wt: Int
            val b0 = packet[pos].toInt() and 0xFF
            if ((b0 and 1) != 0) {
                val tag = b0 ushr 1
                fnum = tag ushr 4
                wt = tag and 0x0F
                pos += 1
            } else if ((b0 and 2) != 0) {
                if (end - pos < 2) throw OmniBufException("omnibuf: truncated 2-byte tag in spliceFields")
                val tag = PrefixVarint.getUShortLE(packet, pos) ushr 2
                fnum = tag ushr 4
                wt = tag and 0x0F
                pos += 2
            } else {
                val tagPacked = OpaqueReader.decodeWideTag(packet, pos, end)
                if (tagPacked < 0L) throw OmniBufException("omnibuf: malformed or truncated tag in spliceFields")
                pos += (tagPacked ushr 33).toInt()
                fnum = ((tagPacked ushr 4) and 0x1FFF_FFFFL).toInt()
                wt = (tagPacked and 0x0FL).toInt()
            }

            val nextPos = if (fnum == 0) {
                OpaqueReader.validateField0(packet, pos, end, wt)
            } else {
                val np = OpaqueReader.skipValidatedHeader(packet, pos, end, wt)
                if (np < 0) throw OmniBufException("omnibuf: malformed or truncated field payload in spliceFields")
                np
            }
            pos = nextPos
            val fieldEnd = pos

            if (fnum > 0 && dirtyFields.contains(fnum)) {
                if (cleanStart < fieldStart) {
                    enc.writeRawBytes(packet, cleanStart, fieldStart - cleanStart)
                }
                if (emitted.add(fnum)) {
                    appendDirty(enc, fnum)
                }
                cleanStart = fieldEnd
            }
        }

        if (cleanStart < end) {
            enc.writeRawBytes(packet, cleanStart, end - cleanStart)
        }

        val remaining = dirtyFields.filter { it > 0 && !emitted.contains(it) }.sorted()
        for (fnum in remaining) {
            appendDirty(enc, fnum)
        }

        return enc.toByteArray()
    }
}
