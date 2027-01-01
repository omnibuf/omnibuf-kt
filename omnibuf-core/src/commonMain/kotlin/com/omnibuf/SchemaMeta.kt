package com.omnibuf

/**
 * Self-describing schema metadata stored in OmniBuf Field #0 (`Tag = 0x19`).
 *
 * ```proto
 * message SchemaMeta {
 *   string type_name = 1;
 *   map<uint32, string> fields = 2;
 *   map<uint32, SchemaMeta> children = 3;
 * }
 * ```
 */
public data class SchemaMeta(
    val typeName: String = "",
    val fields: Map<Int, String> = emptyMap(),
    val children: Map<Int, SchemaMeta> = emptyMap(),
) {
    /**
     * Encodes this [SchemaMeta] as a standalone Field #0 header (`0x19 + len + body`).
     */
    public fun encodeField0(deterministic: Boolean = false): ByteArray {
        val enc = WireEncoder()
        writeField0(enc, deterministic)
        return enc.toByteArray()
    }

    /**
     * Writes Field #0 (`tag = (0 << 4) | WIRE_SUB_MSG`) into [enc].
     */
    public fun writeField0(enc: WireEncoder, deterministic: Boolean = false) {
        val token = enc.beginSubMsgFast(0)
        writeBody(enc, deterministic)
        enc.endContainerAt(token)
    }

    private fun writeBody(enc: WireEncoder, deterministic: Boolean) {
        if (typeName.isNotEmpty()) {
            enc.writeString(1, typeName)
        }
        if (fields.isNotEmpty()) {
            val entries = if (deterministic) {
                fields.entries.sortedBy { it.key.toUInt() }
            } else {
                fields.entries.toList()
            }
            val mapToken = enc.beginTypedMapFast(2, WireType.WIRE_UINT, WireType.WIRE_STRING, entries.size)
            for ((k, v) in entries) {
                if (k <= 0 || k > WireType.MAX_FIELD_NUMBER) {
                    throw OmniBufException("omnibuf: invalid SchemaMeta field number: $k")
                }
                enc.writeVarint(k.toLong() and 0xFFFF_FFFFL)
                enc.writeStringElement(v)
            }
            enc.endContainerAt(mapToken)
        }
        if (children.isNotEmpty()) {
            val entries = if (deterministic) {
                children.entries.sortedBy { it.key.toUInt() }
            } else {
                children.entries.toList()
            }
            val mapToken = enc.beginTypedMapFast(3, WireType.WIRE_UINT, WireType.WIRE_SUB_MSG, entries.size)
            for ((k, child) in entries) {
                if (k <= 0 || k > WireType.MAX_FIELD_NUMBER) {
                    throw OmniBufException("omnibuf: invalid SchemaMeta child field number: $k")
                }
                enc.writeVarint(k.toLong() and 0xFFFF_FFFFL)
                val childToken = enc.beginInlineSubMsgFast()
                child.writeBody(enc, deterministic)
                enc.endContainerAt(childToken)
            }
            enc.endContainerAt(mapToken)
        }
    }

    public companion object {
        /**
         * Merges [base] and [override] following Section 8.2 concatenation semantics.
         */
        public fun merge(base: SchemaMeta?, override: SchemaMeta?): SchemaMeta? {
            if (base == null) return override
            if (override == null) return base
            val mergedType = if (override.typeName.isNotEmpty()) override.typeName else base.typeName
            val mergedFields = LinkedHashMap<Int, String>(base.fields.size + override.fields.size)
            mergedFields.putAll(base.fields)
            mergedFields.putAll(override.fields)

            val mergedChildren = LinkedHashMap<Int, SchemaMeta>(base.children.size + override.children.size)
            mergedChildren.putAll(base.children)
            for ((fnum, child) in override.children) {
                val existing = mergedChildren[fnum]
                mergedChildren[fnum] = if (existing == null) child else merge(existing, child)!!
            }
            return SchemaMeta(mergedType, mergedFields, mergedChildren)
        }

        /**
         * Scans [packet] for all top-level Field #0 blocks and returns their merged [SchemaMeta],
         * or `null` if Field #0 is absent or the packet is malformed.
         */
        public fun readField0(packet: ByteArray): SchemaMeta? {
            if (packet.isEmpty()) return null
            return try {
                var merged: SchemaMeta? = null
                var pos = 0
                val end = packet.size
                while (pos < end) {
                    val tagDec = PrefixVarint.decode(packet, pos, end)
                    val tag = tagDec.value
                    val fnum = tag ushr 4
                    if (fnum.toULong() > WireType.MAX_FIELD_NUMBER.toULong()) return null
                    val wt = (tag and 0x0FL).toInt()
                    pos += tagDec.bytesRead
                    if (fnum == 0L) {
                        if (wt != WireType.WIRE_SUB_MSG) return null
                        val s = WireDecoder.readLengthSlice(packet, pos, end, 0)
                        val m = decode(packet, s.offset, s.length, 1)
                        merged = merge(merged, m)
                        pos = s.end
                    } else {
                        val next = WireDecoder.tryFastSkipValue(packet, pos, end, wt)
                        if (next < 0) return null
                        pos = next
                    }
                }
                merged
            } catch (_: OmniBufException) {
                null
            }
        }

        /**
         * Decodes a [SchemaMeta] body slice at `data[offset until offset + length]`.
         */
        public fun decode(
            data: ByteArray,
            offset: Int = 0,
            length: Int = data.size - offset,
            depth: Int = 1,
            maxNestingDepth: Int = WireDecoder.MAX_CONTAINER_DEPTH,
            maxCollectionElements: Int = UnmarshalOptions.DEFAULT_MAX_COLLECTION_ELEMENTS,
        ): SchemaMeta {
            if (offset < 0 || length < 0 || length > data.size - offset) {
                throw OmniBufException("omnibuf: SchemaMeta slice out of bounds")
            }
            if (depth > maxNestingDepth) {
                throw OmniBufException(
                    "omnibuf: SchemaMeta nesting depth $depth exceeds MaxNestingDepth ($maxNestingDepth)"
                )
            }
            var typeName = ""
            var fields: LinkedHashMap<Int, String>? = null
            var children: LinkedHashMap<Int, SchemaMeta>? = null

            var pos = offset
            val end = offset + length
            while (pos < end) {
                val tagDec = PrefixVarint.decode(data, pos, end)
                val tag = tagDec.value
                val fnum64 = tag ushr 4
                if (fnum64.toULong() > WireType.MAX_FIELD_NUMBER.toULong()) {
                    throw OmniBufException("omnibuf: invalid tag in Field #0 SchemaMeta")
                }
                pos += tagDec.bytesRead
                val fnum = fnum64.toInt()
                val wt = (tag and 0x0FL).toInt()

                when (fnum) {
                    0 -> throw OmniBufException("omnibuf: invalid recursive Field #0 inside SchemaMeta")
                    1 -> {
                        if (wt != WireType.WIRE_STRING) {
                            throw OmniBufException("omnibuf: SchemaMeta field #1 must be WireString")
                        }
                        val s = WireDecoder.readLengthSlice(data, pos, end, 0)
                        typeName = Utf8Codec.decodeStrict(data, s.offset, s.length)
                        pos = s.end
                    }
                    2 -> {
                        if (wt != WireType.WIRE_MAP) {
                            throw OmniBufException("omnibuf: SchemaMeta field #2 must be WireMap")
                        }
                        if (depth + 1 > maxNestingDepth) {
                            throw OmniBufException("omnibuf: SchemaMeta fields map exceeds MaxNestingDepth")
                        }
                        val mapSlice = WireDecoder.readLengthSlice(data, pos, end, 3)
                        pos = mapSlice.end
                        val hdr = WireDecoder.parseMapHeader(data, mapSlice.offset, mapSlice.end, maxCollectionElements)
                        if (hdr.keyWireType != WireType.WIRE_UINT || hdr.valWireType != WireType.WIRE_STRING) {
                            throw OmniBufException("omnibuf: SchemaMeta fields map requires uint->string")
                        }
                        if (fields == null) {
                            fields = LinkedHashMap(minOf(hdr.count, 4096))
                        }
                        var p = hdr.payloadStart
                        val mapEnd = hdr.payloadEnd
                        for (i in 0 until hdr.count) {
                            val kd = PrefixVarint.decode(data, p, mapEnd)
                            val k64 = kd.value.toULong()
                            if (k64 == 0UL || k64 > WireType.MAX_FIELD_NUMBER.toULong()) {
                                throw OmniBufException("omnibuf: invalid field number in SchemaMeta: $k64")
                            }
                            p += kd.bytesRead
                            val ns = WireDecoder.readLengthSlice(data, p, mapEnd, 0)
                            val fieldName = Utf8Codec.decodeStrict(data, ns.offset, ns.length)
                            val key = k64.toInt()
                            if (!fields.containsKey(key) && fields.size >= maxCollectionElements) {
                                throw OmniBufException("omnibuf: accumulated WireMap count exceeds maxCollectionElements")
                            }
                            fields[key] = fieldName
                            p = ns.end
                        }
                        if (p != mapEnd) {
                            throw OmniBufException("omnibuf: SchemaMeta fields map has trailing bytes")
                        }
                    }
                    3 -> {
                        if (wt != WireType.WIRE_MAP) {
                            throw OmniBufException("omnibuf: SchemaMeta field #3 must be WireMap")
                        }
                        if (depth + 1 > maxNestingDepth) {
                            throw OmniBufException("omnibuf: SchemaMeta children map exceeds MaxNestingDepth")
                        }
                        val mapSlice = WireDecoder.readLengthSlice(data, pos, end, 3)
                        pos = mapSlice.end
                        val hdr = WireDecoder.parseMapHeader(data, mapSlice.offset, mapSlice.end, maxCollectionElements)
                        if (hdr.keyWireType != WireType.WIRE_UINT || hdr.valWireType != WireType.WIRE_SUB_MSG) {
                            throw OmniBufException("omnibuf: SchemaMeta children map requires uint->submsg")
                        }
                        val mapChildren = if (hdr.count == 0) null else LinkedHashMap<Int, SchemaMeta>(minOf(hdr.count, 4096))
                        var p = hdr.payloadStart
                        val mapEnd = hdr.payloadEnd
                        for (i in 0 until hdr.count) {
                            val kd = PrefixVarint.decode(data, p, mapEnd)
                            val k64 = kd.value.toULong()
                            if (k64 == 0UL || k64 > WireType.MAX_FIELD_NUMBER.toULong()) {
                                throw OmniBufException("omnibuf: invalid child field number in SchemaMeta: $k64")
                            }
                            p += kd.bytesRead
                            val cs = WireDecoder.readLengthSlice(data, p, mapEnd, 0)
                            val childMeta = decode(
                                data, cs.offset, cs.length, depth + 2, maxNestingDepth, maxCollectionElements
                            )
                            mapChildren!![k64.toInt()] = childMeta
                            p = cs.end
                        }
                        if (p != mapEnd) {
                            throw OmniBufException("omnibuf: SchemaMeta children map has trailing bytes")
                        }
                        if (mapChildren != null) {
                            if (children == null) {
                                children = mapChildren
                            } else {
                                for ((key, childMeta) in mapChildren) {
                                    if (!children.containsKey(key) && children.size >= maxCollectionElements) {
                                        throw OmniBufException(
                                            "omnibuf: accumulated WireMap count exceeds maxCollectionElements"
                                        )
                                    }
                                    children[key] = merge(children[key], childMeta)!!
                                }
                            }
                        }
                    }
                    else -> {
                        pos = WireDecoder.validateValue(
                            data, pos, end, wt, depth, maxNestingDepth, maxCollectionElements
                        )
                    }
                }
            }
            return SchemaMeta(typeName, fields ?: emptyMap(), children ?: emptyMap())
        }
    }
}
