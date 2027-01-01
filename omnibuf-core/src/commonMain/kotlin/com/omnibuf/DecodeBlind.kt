package com.omnibuf

import kotlin.math.abs

/**
 * Schema-less (`TIER_BLIND`) decoder and canonical JSON formatter for OmniBuf v1 packets.
 *
 * Resolves field names from embedded Field #0 [SchemaMeta] headers when present,
 * falling back to `"field_<N>"` for unnamed fields.
 */
public object DecodeBlind {
    private val EMPTY_BYTES = ByteArray(0)
    private const val BASE64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    private class BlindSchema(val local: SchemaMeta, val parent: BlindSchema?) {
        fun resolveName(fieldNum: Int): String {
            var cur: BlindSchema? = this
            while (cur != null) {
                val name = cur.local.fields[fieldNum]
                if (name != null) {
                    return if (name.isEmpty()) "field_$fieldNum" else name
                }
                cur = cur.parent
            }
            return "field_$fieldNum"
        }

        fun childSchema(fieldNum: Int): BlindSchema? {
            val parentChild = parent?.childSchema(fieldNum)
            val localChild = local.children[fieldNum]
            return push(parentChild, localChild)
        }

        companion object {
            fun push(inherited: BlindSchema?, local: SchemaMeta?): BlindSchema? =
                if (local == null) inherited else BlindSchema(local, inherited)
        }
    }

    private data class BlindShape(
        val wt: Int,
        val anyMap: Boolean = false,
        val keyWT: Int = 0,
        val elem: BlindShape? = null,
    )

    private class ByteBufferAcc(initialCap: Int) {
        var buf: ByteArray = ByteArray(maxOf(32, initialCap))
        var size: Int = 0

        fun append(src: ByteArray, off: Int, len: Int) {
            if (len == 0) return
            val needed = size + len
            if (needed > buf.size) {
                var nextCap = buf.size
                while (nextCap < needed) nextCap = nextCap shl 1
                buf = buf.copyOf(nextCap)
            }
            src.copyInto(buf, size, off, off + len)
            size = needed
        }

        fun toByteArray(): ByteArray = buf.copyOf(size)
    }

    /**
     * Decodes [packet] without an external schema into an ordered map.
     * Unsigned 64-bit values (`WireUint`, `WireFixed64`) are represented as [ULong].
     */
    public fun decodeBlind(
        packet: ByteArray,
        options: UnmarshalOptions = UnmarshalOptions.DEFAULT,
    ): Map<String, Any?> {
        if (packet.size > options.maxMessageBytes) {
            throw OmniBufException(
                "omnibuf: packet length ${packet.size} exceeds maxMessageBytes (${options.maxMessageBytes})"
            )
        }
        return decodeBlindSlice(packet, 0, packet.size, null, 0, options)
    }

    /**
     * Decodes [packet] into canonical deterministic JSON matching OmniBuf v1 Section 11.2.
     */
    public fun decodeBlindJson(
        packet: ByteArray,
        fallbackOnNonFinite: Boolean = false,
        options: UnmarshalOptions = UnmarshalOptions.DEFAULT,
    ): String {
        val map = decodeBlind(packet, options)
        if (hasNonFiniteFloat(map)) {
            if (fallbackOnNonFinite) return "{}"
            throw NonFiniteFloatException("omnibuf: non-finite float cannot be represented in JSON")
        }
        val sb = StringBuilder(maxOf(32, minOf(packet.size * 2, 1 shl 20)))
        writeJsonValue(sb, map)
        return sb.toString()
    }

    private fun decodeBlindSlice(
        data: ByteArray,
        offset: Int,
        length: Int,
        inherited: BlindSchema?,
        depth: Int,
        opts: UnmarshalOptions,
    ): Map<String, Any?> {
        val maxDepth = opts.maxNestingDepth
        val maxElems = opts.maxCollectionElements
        if (depth > maxDepth) {
            throw OmniBufException("omnibuf: blind decode depth $depth exceeds MaxNestingDepth ($maxDepth)")
        }

        val end = offset + length

        // Pass 1: Scan top-level headers to validate framing and merge all Field #0 SchemaMeta blocks.
        var localMeta: SchemaMeta? = null
        var pos = offset
        while (pos < end) {
            val tagDec = PrefixVarint.decode(data, pos, end)
            val tag = tagDec.value
            val fnum64 = tag ushr 4
            if (fnum64.toULong() > WireType.MAX_FIELD_NUMBER.toULong()) {
                throw OmniBufException("omnibuf: field number out of range: ${fnum64.toULong()}")
            }
            pos += tagDec.bytesRead
            val wt = (tag and 0x0FL).toInt()
            if (fnum64 == 0L) {
                if (wt != WireType.WIRE_SUB_MSG) {
                    throw OmniBufException("omnibuf: Field #0 requires WireSubMsg")
                }
                val s = WireDecoder.readLengthSlice(data, pos, end, 0)
                val m = SchemaMeta.decode(data, s.offset, s.length, depth + 1, maxDepth, maxElems)
                localMeta = SchemaMeta.merge(localMeta, m)
                pos = s.end
            } else {
                val next = WireDecoder.tryFastSkipValue(data, pos, end, wt)
                if (next < 0) throw OmniBufException("omnibuf: truncated or malformed field at $pos")
                pos = next
            }
        }

        val activeSchema = BlindSchema.push(inherited, localMeta)

        // Pass 2: Decode values, checking Field #0 name collisions and wire-shape invariants.
        val out = LinkedHashMap<String, Any?>()
        val nameOwners = HashMap<String, Int>()
        val fieldShapes = HashMap<Int, BlindShape>()
        var subMsgBuffers: LinkedHashMap<String, ByteBufferAcc>? = null
        var singleSubSlices: LinkedHashMap<String, WireDecoder.Slice>? = null
        var subMsgSchemas: HashMap<String, BlindSchema?>? = null
        var arrayAccumulators: HashMap<String, MutableList<Any?>>? = null
        var mapAccumulators: HashMap<String, MutableMap<String, Any?>>? = null

        pos = offset
        while (pos < end) {
            val tagDec = PrefixVarint.decode(data, pos, end)
            val tag = tagDec.value
            pos += tagDec.bytesRead
            val fnum = (tag ushr 4).toInt()
            val wt = (tag and 0x0FL).toInt()

            if (fnum == 0) {
                val s = WireDecoder.readLengthSlice(data, pos, end, 0)
                pos = s.end
                continue
            }

            val name = activeSchema?.resolveName(fnum) ?: "field_$fnum"
            val prevOwner = nameOwners[name]
            if (prevOwner != null && prevOwner != fnum) {
                throw OmniBufException(
                    "omnibuf: Field #0 name collision on '$name' between fields #$prevOwner and #$fnum"
                )
            }
            nameOwners[name] = fnum

            val shape = parseBlindFieldShape(data, pos, end, wt, depth, maxDepth, maxElems)
            val prevShape = fieldShapes[fnum]
            fieldShapes[fnum] = if (prevShape == null) shape else unifyBlindShapes(prevShape, shape, fnum)

            when (wt) {
                WireType.WIRE_UINT -> {
                    val d = PrefixVarint.decode(data, pos, end)
                    pos += d.bytesRead
                    out[name] = d.value.toULong()
                }
                WireType.WIRE_SINT -> {
                    val d = PrefixVarint.decode(data, pos, end)
                    pos += d.bytesRead
                    out[name] = PrefixVarint.decodeZigZag64(d.value)
                }
                WireType.WIRE_BOOL_FALSE -> out[name] = false
                WireType.WIRE_BOOL_TRUE -> out[name] = true
                WireType.WIRE_FIXED32 -> {
                    if (end - pos < 4) throw OmniBufException("omnibuf: truncated WireFixed32")
                    out[name] = (PrefixVarint.getIntLE(data, pos).toLong() and 0xFFFF_FFFFL)
                    pos += 4
                }
                WireType.WIRE_SFIXED32 -> {
                    if (end - pos < 4) throw OmniBufException("omnibuf: truncated WireSfixed32")
                    out[name] = PrefixVarint.getIntLE(data, pos)
                    pos += 4
                }
                WireType.WIRE_FLOAT32 -> {
                    if (end - pos < 4) throw OmniBufException("omnibuf: truncated WireFloat32")
                    out[name] = Float.fromBits(PrefixVarint.getIntLE(data, pos))
                    pos += 4
                }
                WireType.WIRE_FIXED64 -> {
                    if (end - pos < 8) throw OmniBufException("omnibuf: truncated WireFixed64")
                    out[name] = PrefixVarint.getLongLE(data, pos).toULong()
                    pos += 8
                }
                WireType.WIRE_SFIXED64 -> {
                    if (end - pos < 8) throw OmniBufException("omnibuf: truncated WireSfixed64")
                    out[name] = PrefixVarint.getLongLE(data, pos)
                    pos += 8
                }
                WireType.WIRE_FLOAT64 -> {
                    if (end - pos < 8) throw OmniBufException("omnibuf: truncated WireFloat64")
                    out[name] = Double.fromBits(PrefixVarint.getLongLE(data, pos))
                    pos += 8
                }
                WireType.WIRE_STRING -> {
                    val s = WireDecoder.readLengthSlice(data, pos, end, 0)
                    out[name] = Utf8Codec.decodeStrict(data, s.offset, s.length)
                    pos = s.end
                }
                WireType.WIRE_BYTES -> {
                    val s = WireDecoder.readLengthSlice(data, pos, end, 0)
                    out[name] = if (s.length == 0) EMPTY_BYTES else data.copyOfRange(s.offset, s.end)
                    pos = s.end
                }
                WireType.WIRE_SUB_MSG -> {
                    val s = WireDecoder.readLengthSlice(data, pos, end, 0)
                    pos = s.end
                    if (!out.containsKey(name)) out[name] = null
                    if (singleSubSlices == null) {
                        singleSubSlices = LinkedHashMap()
                        subMsgSchemas = HashMap()
                    }
                    subMsgSchemas!![name] = activeSchema?.childSchema(fnum)
                    val existingBuf = subMsgBuffers?.get(name)
                    if (existingBuf != null) {
                        if (existingBuf.size.toLong() + s.length.toLong() > opts.maxMessageBytes.toLong()) {
                            throw OmniBufException("omnibuf: merged sub-message exceeds maxMessageBytes")
                        }
                        WireDecoder.validateMessage(data, s.offset, s.length, depth + 1, maxDepth, maxElems)
                        existingBuf.append(data, s.offset, s.length)
                    } else if (singleSubSlices.containsKey(name)) {
                        val first = singleSubSlices.remove(name)!!
                        if (first.length.toLong() + s.length.toLong() > opts.maxMessageBytes.toLong()) {
                            throw OmniBufException("omnibuf: merged sub-message exceeds maxMessageBytes")
                        }
                        WireDecoder.validateMessage(data, first.offset, first.length, depth + 1, maxDepth, maxElems)
                        WireDecoder.validateMessage(data, s.offset, s.length, depth + 1, maxDepth, maxElems)
                        if (subMsgBuffers == null) subMsgBuffers = LinkedHashMap()
                        val acc = ByteBufferAcc(first.length + s.length + 32)
                        acc.append(data, first.offset, first.length)
                        acc.append(data, s.offset, s.length)
                        subMsgBuffers[name] = acc
                    } else {
                        singleSubSlices[name] = s
                    }
                }
                WireType.WIRE_ARRAY -> {
                    val s = WireDecoder.readLengthSlice(data, pos, end, 2)
                    pos = s.end
                    val childSchema = activeSchema?.childSchema(fnum)
                    if (arrayAccumulators == null) arrayAccumulators = HashMap()
                    var list = arrayAccumulators[name]
                    if (list == null) {
                        list = ArrayList()
                        arrayAccumulators[name] = list
                        out[name] = list
                    }
                    decodeArrayBodyBlind(list, data, s.offset, s.end, childSchema, depth + 1, opts)
                }
                WireType.WIRE_MAP -> {
                    val s = WireDecoder.readLengthSlice(data, pos, end, 3)
                    pos = s.end
                    val childSchema = activeSchema?.childSchema(fnum)
                    if (mapAccumulators == null) mapAccumulators = HashMap()
                    var map = mapAccumulators[name]
                    if (map == null) {
                        map = LinkedHashMap()
                        mapAccumulators[name] = map
                        out[name] = map
                    }
                    decodeMapBodyBlind(map, data, s.offset, s.end, childSchema, depth + 1, opts)
                }
                WireType.WIRE_EXTENDED ->
                    throw OmniBufException("omnibuf: unrecognized WireExtended field #$fnum")
                else ->
                    throw OmniBufException("omnibuf: unsupported wire type: $wt")
            }
        }

        if (singleSubSlices != null) {
            for ((name, s) in singleSubSlices) {
                out[name] = decodeBlindSlice(data, s.offset, s.length, subMsgSchemas!![name], depth + 1, opts)
            }
        }
        if (subMsgBuffers != null) {
            for ((name, acc) in subMsgBuffers) {
                val mergedBytes = acc.toByteArray()
                out[name] = decodeBlindSlice(mergedBytes, 0, mergedBytes.size, subMsgSchemas!![name], depth + 1, opts)
            }
        }

        return out
    }

    private fun unifyBlindShapes(a: BlindShape?, b: BlindShape?, fnum: Int): BlindShape {
        if (a == null) return b!!
        if (b == null) return a
        if (a.wt != b.wt) {
            throw OmniBufException("omnibuf: wire shape mismatch across concatenated field #$fnum")
        }
        return when (a.wt) {
            WireType.WIRE_ARRAY -> BlindShape(
                WireType.WIRE_ARRAY,
                false,
                0,
                if (a.elem == null) b.elem else if (b.elem == null) a.elem else unifyBlindShapes(a.elem, b.elem, fnum),
            )
            WireType.WIRE_MAP -> {
                if (a.anyMap) return b
                if (b.anyMap) return a
                if (a.keyWT != b.keyWT) {
                    throw OmniBufException("omnibuf: map key wire shape mismatch across field #$fnum")
                }
                BlindShape(
                    WireType.WIRE_MAP,
                    false,
                    a.keyWT,
                    if (a.elem == null) b.elem else if (b.elem == null) a.elem else unifyBlindShapes(a.elem, b.elem, fnum),
                )
            }
            else -> a
        }
    }

    private fun parseBlindFieldShape(
        data: ByteArray,
        pos: Int,
        end: Int,
        wt: Int,
        depth: Int,
        maxNestingDepth: Int,
        maxCollectionElements: Int,
    ): BlindShape {
        if (wt == WireType.WIRE_BOOL_TRUE) {
            return BlindShape(WireType.WIRE_BOOL_FALSE)
        }
        if (wt == WireType.WIRE_ARRAY) {
            val s = WireDecoder.readLengthSlice(data, pos, end, 2)
            return parseBlindContainerShape(
                data, s.offset, s.end, WireType.WIRE_ARRAY, depth + 1, maxNestingDepth, maxCollectionElements, 0
            )
        }
        if (wt == WireType.WIRE_MAP) {
            val s = WireDecoder.readLengthSlice(data, pos, end, 3)
            return parseBlindContainerShape(
                data, s.offset, s.end, WireType.WIRE_MAP, depth + 1, maxNestingDepth, maxCollectionElements, 0
            )
        }
        return BlindShape(wt)
    }

    private fun parseBlindContainerShape(
        data: ByteArray,
        bodyStart: Int,
        bodyEnd: Int,
        containerWT: Int,
        depth: Int,
        maxNestingDepth: Int,
        maxCollectionElements: Int,
        fnum: Int,
    ): BlindShape {
        if (depth > maxNestingDepth) {
            throw OmniBufException("omnibuf: container nesting depth $depth exceeds MaxNestingDepth")
        }
        if (containerWT == WireType.WIRE_ARRAY) {
            val hdr = WireDecoder.parseArrayHeader(data, bodyStart, bodyEnd, maxCollectionElements)
            val elemWT = hdr.elemWireType
            if (elemWT != WireType.WIRE_ARRAY && elemWT != WireType.WIRE_MAP) {
                return BlindShape(WireType.WIRE_ARRAY, false, 0, BlindShape(elemWT))
            }
            if (hdr.count == 0) {
                val emptyElem = if (elemWT == WireType.WIRE_ARRAY) {
                    BlindShape(WireType.WIRE_ARRAY)
                } else {
                    BlindShape(WireType.WIRE_MAP, anyMap = true)
                }
                return BlindShape(WireType.WIRE_ARRAY, false, 0, emptyElem)
            }
            var p = hdr.payloadStart
            val end = hdr.payloadEnd
            val minLen = if (elemWT == WireType.WIRE_ARRAY) 2 else 3
            var elemShape: BlindShape? = null
            for (i in 0 until hdr.count) {
                val s = WireDecoder.readLengthSlice(data, p, end, minLen)
                val child = parseBlindContainerShape(
                    data, s.offset, s.end, elemWT, depth + 1, maxNestingDepth, maxCollectionElements, fnum
                )
                elemShape = if (elemShape == null) child else unifyBlindShapes(elemShape, child, fnum)
                p = s.end
            }
            if (p != end) throw OmniBufException("omnibuf: WireArray has trailing payload bytes")
            return BlindShape(WireType.WIRE_ARRAY, false, 0, elemShape)
        }

        val hdr = WireDecoder.parseMapHeader(data, bodyStart, bodyEnd, maxCollectionElements)
        val keyWT = hdr.keyWireType
        val valWT = hdr.valWireType
        if (valWT == WireType.WIRE_EXTENDED && hdr.count > 0) {
            throw OmniBufException("omnibuf: unsupported WireExtended value in WireMap")
        }
        if (valWT != WireType.WIRE_ARRAY && valWT != WireType.WIRE_MAP) {
            return BlindShape(WireType.WIRE_MAP, false, keyWT, BlindShape(valWT))
        }
        if (hdr.count == 0) {
            val emptyVal = if (valWT == WireType.WIRE_ARRAY) {
                BlindShape(WireType.WIRE_ARRAY)
            } else {
                BlindShape(WireType.WIRE_MAP, anyMap = true)
            }
            return BlindShape(WireType.WIRE_MAP, false, keyWT, emptyVal)
        }
        var p = hdr.payloadStart
        val end = hdr.payloadEnd
        val minLen = if (valWT == WireType.WIRE_ARRAY) 2 else 3
        var valShape: BlindShape? = null
        for (i in 0 until hdr.count) {
            if (keyWT == WireType.WIRE_BOOL_FALSE) {
                if (p >= end || (data[p].toInt() and 0xFF) > 1) {
                    throw OmniBufException("omnibuf: invalid or truncated WireMap boolean key at $p")
                }
                p += 1
            } else {
                val afterKey = WireDecoder.tryFastSkipValue(data, p, end, keyWT)
                if (afterKey < 0) throw OmniBufException("omnibuf: truncated WireMap key at $p")
                p = afterKey
            }
            val vs = WireDecoder.readLengthSlice(data, p, end, minLen)
            val child = parseBlindContainerShape(
                data, vs.offset, vs.end, valWT, depth + 1, maxNestingDepth, maxCollectionElements, fnum
            )
            valShape = if (valShape == null) child else unifyBlindShapes(valShape, child, fnum)
            p = vs.end
        }
        if (p != end) throw OmniBufException("omnibuf: WireMap has trailing payload bytes")
        return BlindShape(WireType.WIRE_MAP, false, keyWT, valShape)
    }

    private fun decodeArrayBodyBlind(
        target: MutableList<Any?>,
        data: ByteArray,
        bodyStart: Int,
        bodyEnd: Int,
        childSchema: BlindSchema?,
        depth: Int,
        opts: UnmarshalOptions,
    ) {
        if (depth > opts.maxNestingDepth) {
            throw OmniBufException("omnibuf: WireArray nesting depth $depth exceeds MaxNestingDepth")
        }
        val hdr = WireDecoder.parseArrayHeader(data, bodyStart, bodyEnd, opts.maxCollectionElements)
        val elemWT = hdr.elemWireType
        if (elemWT == WireType.WIRE_EXTENDED && hdr.count > 0) {
            throw OmniBufException("omnibuf: unsupported WireExtended in WireArray")
        }
        if (target.size.toLong() + hdr.count.toLong() > opts.maxCollectionElements.toLong()) {
            throw OmniBufException("omnibuf: accumulated WireArray count exceeds maxCollectionElements")
        }
        var p = hdr.payloadStart
        val end = hdr.payloadEnd

        for (i in 0 until hdr.count) {
            p = when (elemWT) {
                WireType.WIRE_UINT -> {
                    val d = PrefixVarint.decode(data, p, end)
                    target.add(d.value.toULong())
                    p + d.bytesRead
                }
                WireType.WIRE_SINT -> {
                    val d = PrefixVarint.decode(data, p, end)
                    target.add(PrefixVarint.decodeZigZag64(d.value))
                    p + d.bytesRead
                }
                WireType.WIRE_BOOL_FALSE -> {
                    val b = data[p].toInt() and 0xFF
                    if (b > 1) throw OmniBufException("omnibuf: invalid boolean byte in WireArray: $b")
                    target.add(b == 1)
                    p + 1
                }
                WireType.WIRE_FIXED32 -> {
                    target.add(PrefixVarint.getIntLE(data, p).toLong() and 0xFFFF_FFFFL)
                    p + 4
                }
                WireType.WIRE_SFIXED32 -> {
                    target.add(PrefixVarint.getIntLE(data, p))
                    p + 4
                }
                WireType.WIRE_FLOAT32 -> {
                    target.add(Float.fromBits(PrefixVarint.getIntLE(data, p)))
                    p + 4
                }
                WireType.WIRE_FIXED64 -> {
                    target.add(PrefixVarint.getLongLE(data, p).toULong())
                    p + 8
                }
                WireType.WIRE_SFIXED64 -> {
                    target.add(PrefixVarint.getLongLE(data, p))
                    p + 8
                }
                WireType.WIRE_FLOAT64 -> {
                    target.add(Double.fromBits(PrefixVarint.getLongLE(data, p)))
                    p + 8
                }
                WireType.WIRE_STRING -> {
                    val s = WireDecoder.readLengthSlice(data, p, end, 0)
                    target.add(Utf8Codec.decodeStrict(data, s.offset, s.length))
                    s.end
                }
                WireType.WIRE_BYTES -> {
                    val s = WireDecoder.readLengthSlice(data, p, end, 0)
                    target.add(if (s.length == 0) EMPTY_BYTES else data.copyOfRange(s.offset, s.end))
                    s.end
                }
                WireType.WIRE_SUB_MSG -> {
                    val s = WireDecoder.readLengthSlice(data, p, end, 0)
                    target.add(decodeBlindSlice(data, s.offset, s.length, childSchema, depth + 1, opts))
                    s.end
                }
                WireType.WIRE_ARRAY -> {
                    val s = WireDecoder.readLengthSlice(data, p, end, 2)
                    val nested = ArrayList<Any?>()
                    decodeArrayBodyBlind(nested, data, s.offset, s.end, childSchema, depth + 1, opts)
                    target.add(nested)
                    s.end
                }
                WireType.WIRE_MAP -> {
                    val s = WireDecoder.readLengthSlice(data, p, end, 3)
                    val nested = LinkedHashMap<String, Any?>()
                    decodeMapBodyBlind(nested, data, s.offset, s.end, childSchema, depth + 1, opts)
                    target.add(nested)
                    s.end
                }
                else -> throw OmniBufException("omnibuf: invalid WireArray element type: $elemWT")
            }
        }
        if (p != end) throw OmniBufException("omnibuf: WireArray has trailing payload bytes")
    }

    private fun decodeMapBodyBlind(
        target: MutableMap<String, Any?>,
        data: ByteArray,
        bodyStart: Int,
        bodyEnd: Int,
        childSchema: BlindSchema?,
        depth: Int,
        opts: UnmarshalOptions,
    ) {
        if (depth > opts.maxNestingDepth) {
            throw OmniBufException("omnibuf: WireMap nesting depth $depth exceeds MaxNestingDepth")
        }
        val hdr = WireDecoder.parseMapHeader(data, bodyStart, bodyEnd, opts.maxCollectionElements)
        val keyWT = hdr.keyWireType
        val valWT = hdr.valWireType
        if (valWT == WireType.WIRE_EXTENDED && hdr.count > 0) {
            throw OmniBufException("omnibuf: unsupported WireExtended value in WireMap")
        }
        var p = hdr.payloadStart
        val end = hdr.payloadEnd

        for (i in 0 until hdr.count) {
            val key: String = when (keyWT) {
                WireType.WIRE_STRING -> {
                    val ks = WireDecoder.readLengthSlice(data, p, end, 0)
                    p = ks.end
                    Utf8Codec.decodeStrict(data, ks.offset, ks.length)
                }
                WireType.WIRE_UINT -> {
                    val kd = PrefixVarint.decode(data, p, end)
                    p += kd.bytesRead
                    kd.value.toULong().toString()
                }
                WireType.WIRE_SINT -> {
                    val kd = PrefixVarint.decode(data, p, end)
                    p += kd.bytesRead
                    PrefixVarint.decodeZigZag64(kd.value).toString()
                }
                WireType.WIRE_BOOL_FALSE -> {
                    if (p >= end) throw OmniBufException("omnibuf: truncated WireMap boolean key")
                    val b = data[p++].toInt() and 0xFF
                    if (b > 1) throw OmniBufException("omnibuf: invalid WireMap boolean key byte: $b")
                    if (b == 1) "true" else "false"
                }
                WireType.WIRE_FIXED32 -> {
                    if (end - p < 4) throw OmniBufException("omnibuf: truncated WireMap fixed32 key")
                    val v = PrefixVarint.getIntLE(data, p).toUInt().toString()
                    p += 4
                    v
                }
                WireType.WIRE_SFIXED32 -> {
                    if (end - p < 4) throw OmniBufException("omnibuf: truncated WireMap sfixed32 key")
                    val v = PrefixVarint.getIntLE(data, p).toString()
                    p += 4
                    v
                }
                WireType.WIRE_FIXED64 -> {
                    if (end - p < 8) throw OmniBufException("omnibuf: truncated WireMap fixed64 key")
                    val v = PrefixVarint.getLongLE(data, p).toULong().toString()
                    p += 8
                    v
                }
                WireType.WIRE_SFIXED64 -> {
                    if (end - p < 8) throw OmniBufException("omnibuf: truncated WireMap sfixed64 key")
                    val v = PrefixVarint.getLongLE(data, p).toString()
                    p += 8
                    v
                }
                else -> throw OmniBufException("omnibuf: invalid WireMap key type: $keyWT")
            }

            val value: Any? = when (valWT) {
                WireType.WIRE_UINT -> {
                    val vd = PrefixVarint.decode(data, p, end)
                    p += vd.bytesRead
                    vd.value.toULong()
                }
                WireType.WIRE_SINT -> {
                    val vd = PrefixVarint.decode(data, p, end)
                    p += vd.bytesRead
                    PrefixVarint.decodeZigZag64(vd.value)
                }
                WireType.WIRE_BOOL_FALSE -> {
                    if (p >= end) throw OmniBufException("omnibuf: truncated WireMap boolean value")
                    val b = data[p++].toInt() and 0xFF
                    if (b > 1) throw OmniBufException("omnibuf: invalid WireMap boolean value byte: $b")
                    b == 1
                }
                WireType.WIRE_FIXED32 -> {
                    if (end - p < 4) throw OmniBufException("omnibuf: truncated WireMap fixed32 value")
                    val v = PrefixVarint.getIntLE(data, p).toLong() and 0xFFFF_FFFFL
                    p += 4
                    v
                }
                WireType.WIRE_SFIXED32 -> {
                    if (end - p < 4) throw OmniBufException("omnibuf: truncated WireMap sfixed32 value")
                    val v = PrefixVarint.getIntLE(data, p)
                    p += 4
                    v
                }
                WireType.WIRE_FLOAT32 -> {
                    if (end - p < 4) throw OmniBufException("omnibuf: truncated WireMap float32 value")
                    val v = Float.fromBits(PrefixVarint.getIntLE(data, p))
                    p += 4
                    v
                }
                WireType.WIRE_FIXED64 -> {
                    if (end - p < 8) throw OmniBufException("omnibuf: truncated WireMap fixed64 value")
                    val v = PrefixVarint.getLongLE(data, p).toULong()
                    p += 8
                    v
                }
                WireType.WIRE_SFIXED64 -> {
                    if (end - p < 8) throw OmniBufException("omnibuf: truncated WireMap sfixed64 value")
                    val v = PrefixVarint.getLongLE(data, p)
                    p += 8
                    v
                }
                WireType.WIRE_FLOAT64 -> {
                    if (end - p < 8) throw OmniBufException("omnibuf: truncated WireMap float64 value")
                    val v = Double.fromBits(PrefixVarint.getLongLE(data, p))
                    p += 8
                    v
                }
                WireType.WIRE_STRING -> {
                    val vs = WireDecoder.readLengthSlice(data, p, end, 0)
                    p = vs.end
                    Utf8Codec.decodeStrict(data, vs.offset, vs.length)
                }
                WireType.WIRE_BYTES -> {
                    val vs = WireDecoder.readLengthSlice(data, p, end, 0)
                    p = vs.end
                    if (vs.length == 0) EMPTY_BYTES else data.copyOfRange(vs.offset, vs.end)
                }
                WireType.WIRE_SUB_MSG -> {
                    val vs = WireDecoder.readLengthSlice(data, p, end, 0)
                    p = vs.end
                    decodeBlindSlice(data, vs.offset, vs.length, childSchema, depth + 1, opts)
                }
                WireType.WIRE_ARRAY -> {
                    val vs = WireDecoder.readLengthSlice(data, p, end, 2)
                    p = vs.end
                    val nested = ArrayList<Any?>()
                    decodeArrayBodyBlind(nested, data, vs.offset, vs.end, childSchema, depth + 1, opts)
                    nested
                }
                WireType.WIRE_MAP -> {
                    val vs = WireDecoder.readLengthSlice(data, p, end, 3)
                    p = vs.end
                    val nested = LinkedHashMap<String, Any?>()
                    decodeMapBodyBlind(nested, data, vs.offset, vs.end, childSchema, depth + 1, opts)
                    nested
                }
                WireType.WIRE_EXTENDED ->
                    throw OmniBufException("omnibuf: unsupported WireExtended in WireMap value")
                else -> throw OmniBufException("omnibuf: invalid WireMap value type: $valWT")
            }
            if (!target.containsKey(key) && target.size >= opts.maxCollectionElements) {
                throw OmniBufException("omnibuf: accumulated WireMap count exceeds maxCollectionElements")
            }
            target[key] = value
        }
        if (p != end) throw OmniBufException("omnibuf: WireMap has trailing payload bytes")
    }

    // ========================================================================
    // Pure KMP Deterministic JSON Serializer (Section 11.2)
    // ========================================================================

    private fun hasNonFiniteFloat(value: Any?): Boolean =
        when (value) {
            is Float -> value.isNaN() || value.isInfinite()
            is Double -> value.isNaN() || value.isInfinite()
            is Map<*, *> -> value.values.any { hasNonFiniteFloat(it) }
            is List<*> -> value.any { hasNonFiniteFloat(it) }
            else -> false
        }

    private fun writeJsonValue(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is ULong -> sb.append(value.toString())
            is UInt -> sb.append(value.toString())
            is Float -> sb.append(formatFloat32Json(value))
            is Double -> sb.append(formatFloat64Json(value))
            is Number -> sb.append(value.toString())
            is Boolean -> sb.append(if (value) "true" else "false")
            is String -> writeJsonString(sb, value)
            is ByteArray -> {
                sb.append('"')
                encodeBase64(sb, value)
                sb.append('"')
            }
            is List<*> -> {
                sb.append('[')
                for (i in value.indices) {
                    if (i > 0) sb.append(',')
                    writeJsonValue(sb, value[i])
                }
                sb.append(']')
            }
            is Map<*, *> -> {
                val sorted = value.entries
                    .map { (k, v) -> k.toString() to v }
                    .sortedWith { a, b -> Utf8Codec.compareUtf8(a.first, b.first) }
                sb.append('{')
                for (i in sorted.indices) {
                    if (i > 0) sb.append(',')
                    writeJsonString(sb, sorted[i].first)
                    sb.append(':')
                    writeJsonValue(sb, sorted[i].second)
                }
                sb.append('}')
            }
            else -> writeJsonString(sb, value.toString())
        }
    }

    internal fun formatFloat32Json(f: Float): String {
        val bits = f.toRawBits()
        if (f == 0.0f) return if (bits < 0) "-0" else "0"
        val absVal = abs(f)
        val fixedPoint = absVal >= 1e-6f && absVal < 1e21f
        val s = f.toString()
        val parsed = parseDecimalParts(s)
        // Find shortest round-trip decimal representation for binary32 (also normalizes JS Number widening).
        val maxP = minOf(9, parsed.digits.length)
        for (p in 1..maxP) {
            val rounded = roundToSigDigits(parsed, p)
            val candStr = formatDecimalParts(rounded, fixedPoint)
            if (candStr.toFloatOrNull()?.toRawBits() == bits) {
                return candStr
            }
        }
        return formatDecimalParts(parsed, fixedPoint)
    }

    internal fun formatFloat64Json(d: Double): String {
        val bits = d.toRawBits()
        if (d == 0.0) return if (bits < 0L) "-0" else "0"
        val absVal = abs(d)
        val fixedPoint = absVal >= 1e-6 && absVal < 1e21
        val s = d.toString()
        val parsed = parseDecimalParts(s)
        val cand = if (parsed.digits.length == 2 && s.indexOfAny(charArrayOf('e', 'E')) >= 0) {
            val rounded = roundToSigDigits(parsed, 1)
            val candStr = formatDecimalParts(rounded, fixedPoint)
            if (candStr.toDoubleOrNull()?.toRawBits() == bits) rounded else parsed
        } else {
            parsed
        }
        return formatDecimalParts(cand, fixedPoint)
    }

    private data class DecimalParts(
        val negative: Boolean,
        val digits: String, // significant digits without leading/trailing zeros
        val exp10: Int,     // decimal point position relative to start of digits: value = 0.digits * 10^exp10? No: value = digits[0].digits[1..] * 10^exp10
    )

    private fun parseDecimalParts(raw: String): DecimalParts {
        var idx = 0
        val neg = raw.startsWith("-")
        if (neg || raw.startsWith("+")) idx++
        val ePos = raw.indexOfAny(charArrayOf('e', 'E'), idx)
        val mantissa = if (ePos >= 0) raw.substring(idx, ePos) else raw.substring(idx)
        val explicitExp = if (ePos >= 0) raw.substring(ePos + 1).toInt() else 0

        val dotPos = mantissa.indexOf('.')
        val rawDigits = if (dotPos >= 0) {
            mantissa.substring(0, dotPos) + mantissa.substring(dotPos + 1)
        } else {
            mantissa
        }
        val intDigits = if (dotPos >= 0) dotPos else mantissa.length

        var firstNonZero = 0
        while (firstNonZero < rawDigits.length && rawDigits[firstNonZero] == '0') firstNonZero++
        var lastNonZero = rawDigits.length - 1
        while (lastNonZero > firstNonZero && rawDigits[lastNonZero] == '0') lastNonZero--

        if (firstNonZero >= rawDigits.length) {
            return DecimalParts(neg, "0", 0)
        }
        val sig = rawDigits.substring(firstNonZero, lastNonZero + 1)
        // Value = sig[0].sig[1..] * 10^(intDigits - firstNonZero - 1 + explicitExp)
        val exp = (intDigits - firstNonZero - 1) + explicitExp
        return DecimalParts(neg, sig, exp)
    }

    private fun roundToSigDigits(parts: DecimalParts, sigCount: Int): DecimalParts {
        val digits = parts.digits
        if (digits.length <= sigCount) return parts
        val nextDigit = digits[sigCount] - '0'
        val hasRemainder = (sigCount + 1 until digits.length).any { digits[it] != '0' }
        val lastKept = digits[sigCount - 1] - '0'
        val roundUp = when {
            nextDigit > 5 -> true
            nextDigit < 5 -> false
            hasRemainder -> true
            else -> (lastKept % 2) != 0
        }
        val chars = digits.substring(0, sigCount).toCharArray()
        var exp = parts.exp10
        if (roundUp) {
            var carry = 1
            for (i in sigCount - 1 downTo 0) {
                val sum = (chars[i] - '0') + carry
                if (sum == 10) {
                    chars[i] = '0'
                } else {
                    chars[i] = ('0'.code + sum).toChar()
                    carry = 0
                    break
                }
            }
            if (carry != 0) {
                return DecimalParts(parts.negative, "1", exp + 1)
            }
        }
        var endIdx = sigCount - 1
        while (endIdx > 0 && chars[endIdx] == '0') endIdx--
        return DecimalParts(parts.negative, chars.concatToString(0, endIdx + 1), exp)
    }

    private fun formatDecimalParts(parts: DecimalParts, fixedPoint: Boolean): String {
        val sb = StringBuilder(32)
        if (parts.negative) sb.append('-')
        val digits = parts.digits
        val exp = parts.exp10
        if (fixedPoint) {
            val pointPos = exp + 1 // number of digits before decimal point
            if (pointPos <= 0) {
                sb.append("0.")
                repeat(-pointPos) { sb.append('0') }
                sb.append(digits)
            } else if (pointPos >= digits.length) {
                sb.append(digits)
                repeat(pointPos - digits.length) { sb.append('0') }
            } else {
                sb.append(digits, 0, pointPos)
                sb.append('.')
                sb.append(digits, pointPos, digits.length)
            }
        } else {
            sb.append(digits[0])
            if (digits.length > 1) {
                sb.append('.')
                sb.append(digits, 1, digits.length)
            }
            sb.append('e')
            if (exp >= 0) sb.append('+')
            sb.append(exp)
        }
        return sb.toString()
    }

    internal fun encodeBase64(sb: StringBuilder, data: ByteArray) {
        var i = 0
        val len = data.size
        while (i + 3 <= len) {
            val v = ((data[i].toInt() and 0xFF) shl 16) or
                ((data[i + 1].toInt() and 0xFF) shl 8) or
                (data[i + 2].toInt() and 0xFF)
            sb.append(BASE64_ALPHABET[(v ushr 18) and 0x3F])
            sb.append(BASE64_ALPHABET[(v ushr 12) and 0x3F])
            sb.append(BASE64_ALPHABET[(v ushr 6) and 0x3F])
            sb.append(BASE64_ALPHABET[v and 0x3F])
            i += 3
        }
        val rem = len - i
        if (rem == 1) {
            val v = data[i].toInt() and 0xFF
            sb.append(BASE64_ALPHABET[v ushr 2])
            sb.append(BASE64_ALPHABET[(v and 0x03) shl 4])
            sb.append("==")
        } else if (rem == 2) {
            val v = ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
            sb.append(BASE64_ALPHABET[v ushr 10])
            sb.append(BASE64_ALPHABET[(v ushr 4) and 0x3F])
            sb.append(BASE64_ALPHABET[(v and 0x0F) shl 2])
            sb.append('=')
        }
    }

    private fun writeJsonString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (c.code < 0x20) {
                        sb.append("\\u")
                        sb.append(c.code.toString(16).padStart(4, '0'))
                    } else {
                        sb.append(c)
                    }
                }
            }
        }
        sb.append('"')
    }
}
