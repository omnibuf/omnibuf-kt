@file:OptIn(ExperimentalSerializationApi::class)

package com.omnibuf.serialization

import com.omnibuf.MarshalOptions
import com.omnibuf.OmniBufException
import com.omnibuf.PrefixVarint
import com.omnibuf.SchemaMeta
import com.omnibuf.UnmarshalOptions
import com.omnibuf.Utf8Codec
import com.omnibuf.WireDecoder
import com.omnibuf.WireEncoder
import com.omnibuf.WireType
import kotlinx.serialization.BinaryFormat
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.SerialKind
import kotlinx.serialization.descriptors.StructureKind
import kotlinx.serialization.encoding.AbstractDecoder
import kotlinx.serialization.encoding.AbstractEncoder
import kotlinx.serialization.encoding.CompositeDecoder
import kotlinx.serialization.encoding.CompositeEncoder
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.modules.EmptySerializersModule
import kotlinx.serialization.modules.SerializersModule

/**
 * Pure Kotlin Multiplatform `kotlinx.serialization` [BinaryFormat] for OmniBuf v1.
 *
 * Encodes and decodes `@Serializable` classes, lists, maps, enums, unsigned integers,
 * and nested messages with zero reflection across JVM, Native, JS, and WasmJs.
 */
public open class OmniBuf(
    public val marshalOptions: MarshalOptions = MarshalOptions.DEFAULT,
    public val unmarshalOptions: UnmarshalOptions = UnmarshalOptions.DEFAULT,
    override val serializersModule: SerializersModule = EmptySerializersModule(),
) : BinaryFormat {

    public companion object Default : OmniBuf() {
        public val Deterministic: OmniBuf = OmniBuf(MarshalOptions.DETERMINISTIC)
        public val SelfDescribing: OmniBuf = OmniBuf(MarshalOptions.SELF_DESCRIBING)
        public val DeterministicSelfDescribing: OmniBuf = OmniBuf(MarshalOptions.DETERMINISTIC_SELF_DESCRIBING)
    }

    public fun withOptions(
        marshalOptions: MarshalOptions = this.marshalOptions,
        unmarshalOptions: UnmarshalOptions = this.unmarshalOptions,
    ): OmniBuf = OmniBuf(marshalOptions, unmarshalOptions, serializersModule)

    override fun <T> encodeToByteArray(serializer: SerializationStrategy<T>, value: T): ByteArray =
        encodeToByteArray(serializer, value, marshalOptions)

    public fun <T> encodeToByteArray(
        serializer: SerializationStrategy<T>,
        value: T,
        options: MarshalOptions,
    ): ByteArray {
        val desc = serializer.descriptor
        if (options.selfDescribing) {
            val bodyEnc = WireEncoder()
            val cyclic = isDescriptorCyclic(desc, HashSet())
            val rootEncoder = RootMessageEncoder(bodyEnc, serializersModule, options.deterministic, collectValueMeta = cyclic, schemaDepth = 1)
            serializer.serialize(rootEncoder, value)
            val bodyBytes = bodyEnc.toByteArray()
            val meta = if (cyclic) {
                rootEncoder.builtValueMeta
            } else {
                buildStaticSchemaMeta(desc, 1, HashSet())
            }
            if (meta == null) return bodyBytes
            val fullEnc = WireEncoder(bodyBytes.size + 64)
            meta.writeField0(fullEnc, options.deterministic)
            fullEnc.writeRawBytes(bodyBytes)
            return fullEnc.toByteArray()
        }
        val enc = WireEncoder()
        val rootEncoder = RootMessageEncoder(enc, serializersModule, options.deterministic, collectValueMeta = false, schemaDepth = 1)
        serializer.serialize(rootEncoder, value)
        return enc.toByteArray()
    }

    override fun <T> decodeFromByteArray(deserializer: DeserializationStrategy<T>, bytes: ByteArray): T =
        decodeFromByteArray(deserializer, bytes, unmarshalOptions)

    public fun <T> decodeFromByteArray(
        deserializer: DeserializationStrategy<T>,
        bytes: ByteArray,
        options: UnmarshalOptions,
    ): T {
        if (bytes.size > options.maxMessageBytes) {
            throw OmniBufException(
                "omnibuf: packet length ${bytes.size} exceeds maxMessageBytes (${options.maxMessageBytes})"
            )
        }
        val rootDecoder = MessageSliceDecoder(bytes, 0, bytes.size, 0, options, serializersModule)
        return deserializer.deserialize(rootDecoder)
    }
}

// ============================================================================
// Descriptor Inspection & SchemaMeta Helpers
// ============================================================================

private data class FieldSpec(
    val index: Int,
    val id: Int,
    val wireKind: WireKind,
    val schemaName: String,
    val descriptor: SerialDescriptor,
    val isNullable: Boolean,
    val wireType: Int,
)

private fun isByteArrayDescriptor(desc: SerialDescriptor): Boolean =
    desc.kind == StructureKind.LIST &&
        (desc.serialName == "kotlin.ByteArray" || desc.serialName == "kotlin.ByteArray?")

private fun unsignedInlineKind(desc: SerialDescriptor): String? {
    if (!desc.isInline) return null
    val base = desc.serialName.removeSuffix("?")
    return when (base) {
        "kotlin.UByte", "kotlin.UShort", "kotlin.UInt", "kotlin.ULong" -> base
        else -> null
    }
}

private fun resolveScalarWireType(desc: SerialDescriptor, kindOverride: WireKind): Int {
    if (isByteArrayDescriptor(desc)) return WireType.WIRE_BYTES
    val uKind = unsignedInlineKind(desc)
    if (uKind != null) {
        return when (kindOverride) {
            WireKind.DEFAULT, WireKind.UINT -> WireType.WIRE_UINT
            WireKind.SINT -> WireType.WIRE_SINT
            WireKind.FIXED32 -> WireType.WIRE_FIXED32
            WireKind.FIXED64 -> WireType.WIRE_FIXED64
            WireKind.SFIXED32 -> WireType.WIRE_SFIXED32
            WireKind.SFIXED64 -> WireType.WIRE_SFIXED64
        }
    }
    return when (desc.kind) {
        PrimitiveKind.BOOLEAN -> WireType.WIRE_BOOL_FALSE
        PrimitiveKind.BYTE, PrimitiveKind.SHORT, PrimitiveKind.INT -> when (kindOverride) {
            WireKind.DEFAULT, WireKind.SINT -> WireType.WIRE_SINT
            WireKind.UINT -> WireType.WIRE_UINT
            WireKind.FIXED32 -> WireType.WIRE_FIXED32
            WireKind.SFIXED32 -> WireType.WIRE_SFIXED32
            WireKind.FIXED64 -> WireType.WIRE_FIXED64
            WireKind.SFIXED64 -> WireType.WIRE_SFIXED64
        }
        PrimitiveKind.LONG -> when (kindOverride) {
            WireKind.DEFAULT, WireKind.SINT -> WireType.WIRE_SINT
            WireKind.UINT -> WireType.WIRE_UINT
            WireKind.FIXED64 -> WireType.WIRE_FIXED64
            WireKind.SFIXED64 -> WireType.WIRE_SFIXED64
            WireKind.FIXED32 -> WireType.WIRE_FIXED32
            WireKind.SFIXED32 -> WireType.WIRE_SFIXED32
        }
        PrimitiveKind.FLOAT -> WireType.WIRE_FLOAT32
        PrimitiveKind.DOUBLE -> WireType.WIRE_FLOAT64
        PrimitiveKind.STRING, PrimitiveKind.CHAR -> WireType.WIRE_STRING
        SerialKind.ENUM -> WireType.WIRE_SINT
        StructureKind.LIST -> WireType.WIRE_ARRAY
        StructureKind.MAP -> WireType.WIRE_MAP
        StructureKind.CLASS, StructureKind.OBJECT -> WireType.WIRE_SUB_MSG
        else -> throw OmniBufException("omnibuf: unsupported kotlinx.serialization kind ${desc.kind} (${desc.serialName})")
    }
}

private fun extractMessageName(desc: SerialDescriptor): String {
    for (ann in desc.annotations) {
        if (ann is OmniBufMessage && ann.name.isNotEmpty()) {
            return ann.name
        }
    }
    val raw = desc.serialName.removeSuffix("?")
    return raw.substringAfterLast('.')
}

private fun extractFieldSpecs(desc: SerialDescriptor): List<FieldSpec> {
    val count = desc.elementsCount
    val result = ArrayList<FieldSpec>(count)
    val seenIds = HashSet<Int>(count * 2)
    for (i in 0 until count) {
        var id = i + 1
        var wireKind = WireKind.DEFAULT
        var customName = ""
        for (ann in desc.getElementAnnotations(i)) {
            if (ann is OmniBufField) {
                id = ann.id
                wireKind = ann.wire
                customName = ann.name
            }
        }
        if (id <= 0 || id > WireType.MAX_FIELD_NUMBER) {
            throw OmniBufException("omnibuf: @OmniBufField id out of range ($id) on ${desc.serialName}.${desc.getElementName(i)}")
        }
        if (!seenIds.add(id)) {
            throw OmniBufException("omnibuf: duplicate @OmniBufField id $id on ${desc.serialName}")
        }
        val elemDesc = desc.getElementDescriptor(i)
        val schemaName = if (customName.isNotEmpty()) customName else desc.getElementName(i)
        val wt = resolveScalarWireType(elemDesc, wireKind)
        result.add(FieldSpec(i, id, wireKind, schemaName, elemDesc, elemDesc.isNullable, wt))
    }
    return result
}

private fun unwrapChildMessageDescriptor(desc: SerialDescriptor): SerialDescriptor? {
    if (isByteArrayDescriptor(desc) || unsignedInlineKind(desc) != null) return null
    return when (desc.kind) {
        StructureKind.CLASS, StructureKind.OBJECT -> desc
        StructureKind.LIST -> unwrapChildMessageDescriptor(desc.getElementDescriptor(0))
        StructureKind.MAP -> unwrapChildMessageDescriptor(desc.getElementDescriptor(1))
        else -> null
    }
}

private fun isDescriptorCyclic(desc: SerialDescriptor, active: MutableSet<String>): Boolean {
    val name = desc.serialName.removeSuffix("?")
    if (!active.add(name)) return true
    try {
        for (i in 0 until desc.elementsCount) {
            val child = unwrapChildMessageDescriptor(desc.getElementDescriptor(i))
            if (child != null && isDescriptorCyclic(child, active)) {
                return true
            }
        }
        return false
    } finally {
        active.remove(name)
    }
}

private fun buildStaticSchemaMeta(
    desc: SerialDescriptor,
    schemaDepth: Int,
    active: MutableSet<String>,
): SchemaMeta? {
    if (schemaDepth + 1 > WireDecoder.MAX_CONTAINER_DEPTH) return null
    val name = desc.serialName.removeSuffix("?")
    if (!active.add(name)) return null
    try {
        val specs = extractFieldSpecs(desc).sortedBy { it.id }
        val fields = LinkedHashMap<Int, String>(specs.size)
        var children: LinkedHashMap<Int, SchemaMeta>? = null
        for (f in specs) {
            fields[f.id] = f.schemaName
            val childDesc = unwrapChildMessageDescriptor(f.descriptor)
            if (childDesc != null && schemaDepth + 3 <= WireDecoder.MAX_CONTAINER_DEPTH) {
                val childMeta = buildStaticSchemaMeta(childDesc, schemaDepth + 2, active)
                if (childMeta != null) {
                    if (children == null) children = LinkedHashMap()
                    children[f.id] = childMeta
                }
            }
        }
        return SchemaMeta(extractMessageName(desc), fields, children ?: emptyMap())
    } finally {
        active.remove(name)
    }
}

// ============================================================================
// Encoding
// ============================================================================

private class RootMessageEncoder(
    private val out: WireEncoder,
    override val serializersModule: SerializersModule,
    private val deterministic: Boolean,
    private val collectValueMeta: Boolean,
    private val schemaDepth: Int,
    private val encodeDepth: Int = 0,
) : AbstractEncoder() {
    var builtValueMeta: SchemaMeta? = null

    override fun beginStructure(descriptor: SerialDescriptor): CompositeEncoder {
        if (encodeDepth > WireDecoder.MAX_CONTAINER_DEPTH) {
            throw OmniBufException(
                "omnibuf: container nesting depth $encodeDepth exceeds MaxNestingDepth (${WireDecoder.MAX_CONTAINER_DEPTH})"
            )
        }
        val specs = extractFieldSpecs(descriptor)
        return MessageCompositeEncoder(out, descriptor, specs, serializersModule, deterministic, collectValueMeta, schemaDepth, encodeDepth) {
            builtValueMeta = it
        }
    }
}

private class MessageCompositeEncoder(
    private val parentOut: WireEncoder,
    private val messageDesc: SerialDescriptor,
    private val specs: List<FieldSpec>,
    override val serializersModule: SerializersModule,
    private val deterministic: Boolean,
    private val collectValueMeta: Boolean,
    private val schemaDepth: Int,
    private val encodeDepth: Int = 0,
    private val onMetaBuilt: ((SchemaMeta?) -> Unit)? = null,
) : CompositeEncoder {

    private val alreadyAscending: Boolean = run {
        var ok = true
        for (i in 1 until specs.size) {
            if (specs[i].id < specs[i - 1].id) {
                ok = false
                break
            }
        }
        ok
    }

    private val bufferedFields: MutableList<Pair<Int, ByteArray>>? =
        if (deterministic && !alreadyAscending) ArrayList(specs.size) else null

    private var valueChildMetas: LinkedHashMap<Int, SchemaMeta>? = null

    private fun recordChildMeta(fieldId: Int, child: SchemaMeta?) {
        if (!collectValueMeta || child == null || schemaDepth + 3 > WireDecoder.MAX_CONTAINER_DEPTH) return
        val map = valueChildMetas ?: LinkedHashMap<Int, SchemaMeta>().also { valueChildMetas = it }
        map[fieldId] = SchemaMeta.merge(map[fieldId], child)!!
    }

    private inline fun emitField(fieldId: Int, block: (WireEncoder) -> Unit) {
        val bufList = bufferedFields
        if (bufList != null) {
            val tmp = WireEncoder(32)
            block(tmp)
            val bytes = tmp.toByteArray()
            if (bytes.isNotEmpty()) {
                bufList.add(fieldId to bytes)
            }
        } else {
            block(parentOut)
        }
    }

    override fun shouldEncodeElementDefault(descriptor: SerialDescriptor, index: Int): Boolean = true

    override fun encodeBooleanElement(descriptor: SerialDescriptor, index: Int, value: Boolean) {
        val spec = specs[index]
        if (!spec.isNullable && !value) return
        emitField(spec.id) { it.writeBool(spec.id, value) }
    }

    override fun encodeByteElement(descriptor: SerialDescriptor, index: Int, value: Byte) {
        encodeIntWithWire(specs[index], value.toInt())
    }

    override fun encodeShortElement(descriptor: SerialDescriptor, index: Int, value: Short) {
        encodeIntWithWire(specs[index], value.toInt())
    }

    override fun encodeIntElement(descriptor: SerialDescriptor, index: Int, value: Int) {
        encodeIntWithWire(specs[index], value)
    }

    override fun encodeLongElement(descriptor: SerialDescriptor, index: Int, value: Long) {
        encodeLongWithWire(specs[index], value)
    }

    override fun encodeFloatElement(descriptor: SerialDescriptor, index: Int, value: Float) {
        val spec = specs[index]
        // Preserve -0.0f: only omit +0.0f (all-zero raw bits) for non-nullable implicit presence.
        if (!spec.isNullable && value.toRawBits() == 0) return
        emitField(spec.id) { it.writeFloat32(spec.id, value) }
    }

    override fun encodeDoubleElement(descriptor: SerialDescriptor, index: Int, value: Double) {
        val spec = specs[index]
        // Preserve -0.0: only omit +0.0 (all-zero raw bits) for non-nullable implicit presence.
        if (!spec.isNullable && value.toRawBits() == 0L) return
        emitField(spec.id) { it.writeFloat64(spec.id, value) }
    }

    override fun encodeCharElement(descriptor: SerialDescriptor, index: Int, value: Char) {
        val spec = specs[index]
        if (!spec.isNullable && value.code == 0) return
        emitField(spec.id) { it.writeString(spec.id, value.toString()) }
    }

    override fun encodeStringElement(descriptor: SerialDescriptor, index: Int, value: String) {
        val spec = specs[index]
        if (!spec.isNullable && value.isEmpty()) return
        emitField(spec.id) { it.writeString(spec.id, value) }
    }

    override fun encodeInlineElement(descriptor: SerialDescriptor, index: Int): Encoder {
        val spec = specs[index]
        return InlineFieldEncoder(spec, spec.isNullable)
    }

    override fun <T> encodeSerializableElement(
        descriptor: SerialDescriptor,
        index: Int,
        serializer: SerializationStrategy<T>,
        value: T,
    ) {
        val spec = specs[index]
        encodeTypedFieldValue(spec, serializer, value, explicitPresence = spec.isNullable)
    }

    override fun <T : Any> encodeNullableSerializableElement(
        descriptor: SerialDescriptor,
        index: Int,
        serializer: SerializationStrategy<T>,
        value: T?,
    ) {
        if (value == null) return
        val spec = specs[index]
        encodeTypedFieldValue(spec, serializer, value, explicitPresence = true)
    }

    private fun <T> encodeTypedFieldValue(
        spec: FieldSpec,
        serializer: SerializationStrategy<T>,
        value: T,
        explicitPresence: Boolean,
    ) {
        val elemDesc = spec.descriptor
        if (isByteArrayDescriptor(elemDesc)) {
            val bytes = value as ByteArray
            if (!explicitPresence && bytes.isEmpty()) return
            emitField(spec.id) { it.writeBytes(spec.id, bytes) }
            return
        }
        if (unsignedInlineKind(elemDesc) != null) {
            val inlineEnc = InlineFieldEncoder(spec, explicitPresence)
            serializer.serialize(inlineEnc, value)
            return
        }
        when (elemDesc.kind) {
            SerialKind.ENUM -> {
                val enumEnc = EnumFieldEncoder(spec, explicitPresence)
                serializer.serialize(enumEnc, value)
            }
            StructureKind.LIST -> {
                val collector = ListElementCollector(
                    elemDesc.getElementDescriptor(0),
                    spec.wireKind,
                    serializersModule,
                    deterministic,
                    collectValueMeta,
                    schemaDepth + 2,
                    encodeDepth + 1,
                ) { childMeta -> recordChildMeta(spec.id, childMeta) }
                serializer.serialize(collector, value)
                if (collector.count == 0 && !explicitPresence) return
                if (encodeDepth + 1 > WireDecoder.MAX_CONTAINER_DEPTH) {
                    throw OmniBufException(
                        "omnibuf: container nesting depth ${encodeDepth + 1} exceeds MaxNestingDepth (${WireDecoder.MAX_CONTAINER_DEPTH})"
                    )
                }
                emitField(spec.id) { enc ->
                    val token = enc.beginTypedArrayFast(spec.id, collector.elemWireType, collector.count)
                    enc.writeRawBytes(collector.payloadBytes())
                    enc.endContainerAt(token)
                }
            }
            StructureKind.MAP -> {
                val keyDesc = elemDesc.getElementDescriptor(0)
                val valDesc = elemDesc.getElementDescriptor(1)
                val collector = MapEntryCollector(
                    keyDesc,
                    valDesc,
                    spec.wireKind,
                    serializersModule,
                    deterministic,
                    collectValueMeta,
                    schemaDepth + 2,
                    encodeDepth + 1,
                ) { childMeta -> recordChildMeta(spec.id, childMeta) }
                serializer.serialize(collector, value)
                if (collector.entries.isEmpty() && !explicitPresence) return
                if (encodeDepth + 1 > WireDecoder.MAX_CONTAINER_DEPTH) {
                    throw OmniBufException(
                        "omnibuf: container nesting depth ${encodeDepth + 1} exceeds MaxNestingDepth (${WireDecoder.MAX_CONTAINER_DEPTH})"
                    )
                }
                emitField(spec.id) { enc ->
                    collector.writeFieldMap(enc, spec.id)
                }
            }
            StructureKind.CLASS, StructureKind.OBJECT -> {
                if (encodeDepth + 1 > WireDecoder.MAX_CONTAINER_DEPTH) {
                    throw OmniBufException(
                        "omnibuf: container nesting depth ${encodeDepth + 1} exceeds MaxNestingDepth (${WireDecoder.MAX_CONTAINER_DEPTH})"
                    )
                }
                emitField(spec.id) { enc ->
                    val token = enc.beginSubMsgFast(spec.id)
                    val subRoot = RootMessageEncoder(
                        enc,
                        serializersModule,
                        deterministic,
                        collectValueMeta && schemaDepth + 3 <= WireDecoder.MAX_CONTAINER_DEPTH,
                        schemaDepth + 2,
                        encodeDepth + 1,
                    )
                    serializer.serialize(subRoot, value)
                    enc.endContainerAt(token)
                    recordChildMeta(spec.id, subRoot.builtValueMeta)
                }
            }
            else -> {
                val scalarEnc = ScalarFieldEncoder(spec, explicitPresence)
                serializer.serialize(scalarEnc, value)
            }
        }
    }

    private fun encodeIntWithWire(spec: FieldSpec, value: Int, explicitPresence: Boolean = spec.isNullable) {
        if (!explicitPresence && value == 0) return
        emitField(spec.id) { enc ->
            when (spec.wireType) {
                WireType.WIRE_UINT -> enc.writeUint32(spec.id, value)
                WireType.WIRE_SINT -> enc.writeSint32(spec.id, value)
                WireType.WIRE_FIXED32 -> enc.writeFixed32(spec.id, value)
                WireType.WIRE_SFIXED32 -> enc.writeSfixed32(spec.id, value)
                WireType.WIRE_FIXED64 -> enc.writeFixed64(spec.id, value.toLong() and 0xFFFF_FFFFL)
                WireType.WIRE_SFIXED64 -> enc.writeSfixed64(spec.id, value.toLong())
                else -> enc.writeSint32(spec.id, value)
            }
        }
    }

    private fun encodeLongWithWire(spec: FieldSpec, value: Long, explicitPresence: Boolean = spec.isNullable) {
        if (!explicitPresence && value == 0L) return
        emitField(spec.id) { enc ->
            when (spec.wireType) {
                WireType.WIRE_UINT -> enc.writeUint(spec.id, value)
                WireType.WIRE_SINT -> enc.writeSint(spec.id, value)
                WireType.WIRE_FIXED64 -> enc.writeFixed64(spec.id, value)
                WireType.WIRE_SFIXED64 -> enc.writeSfixed64(spec.id, value)
                WireType.WIRE_FIXED32 -> enc.writeFixed32(spec.id, value.toInt())
                WireType.WIRE_SFIXED32 -> enc.writeSfixed32(spec.id, value.toInt())
                else -> enc.writeSint(spec.id, value)
            }
        }
    }

    override fun endStructure(descriptor: SerialDescriptor) {
        val bufList = bufferedFields
        if (bufList != null && bufList.isNotEmpty()) {
            bufList.sortBy { it.first }
            for ((_, bytes) in bufList) {
                parentOut.writeRawBytes(bytes)
            }
        }
        if (collectValueMeta && onMetaBuilt != null && schemaDepth + 1 <= WireDecoder.MAX_CONTAINER_DEPTH) {
            val fieldMap = LinkedHashMap<Int, String>(specs.size)
            for (s in specs.sortedBy { it.id }) {
                fieldMap[s.id] = s.schemaName
            }
            onMetaBuilt.invoke(SchemaMeta(extractMessageName(messageDesc), fieldMap, valueChildMetas ?: emptyMap()))
        }
    }

    private inner class InlineFieldEncoder(
        private val spec: FieldSpec,
        private val explicitPresence: Boolean,
    ) : AbstractEncoder() {
        override val serializersModule: SerializersModule get() = this@MessageCompositeEncoder.serializersModule
        override fun encodeInline(descriptor: SerialDescriptor): Encoder = this
        override fun encodeByte(value: Byte) = encodeIntWithWire(spec, value.toInt() and 0xFF, explicitPresence)
        override fun encodeShort(value: Short) = encodeIntWithWire(spec, value.toInt() and 0xFFFF, explicitPresence)
        override fun encodeInt(value: Int) = encodeIntWithWire(spec, value, explicitPresence)
        override fun encodeLong(value: Long) = encodeLongWithWire(spec, value, explicitPresence)
    }

    private inner class EnumFieldEncoder(
        private val spec: FieldSpec,
        private val explicitPresence: Boolean,
    ) : AbstractEncoder() {
        override val serializersModule: SerializersModule get() = this@MessageCompositeEncoder.serializersModule
        override fun encodeEnum(enumDescriptor: SerialDescriptor, index: Int) {
            if (!explicitPresence && index == 0) return
            emitField(spec.id) { it.writeSint32(spec.id, index) }
        }
    }

    private inner class ScalarFieldEncoder(
        private val spec: FieldSpec,
        private val explicitPresence: Boolean,
    ) : AbstractEncoder() {
        override val serializersModule: SerializersModule get() = this@MessageCompositeEncoder.serializersModule
        override fun encodeBoolean(value: Boolean) {
            if (!explicitPresence && !value) return
            emitField(spec.id) { it.writeBool(spec.id, value) }
        }
        override fun encodeByte(value: Byte) = encodeIntWithWire(spec, value.toInt(), explicitPresence)
        override fun encodeShort(value: Short) = encodeIntWithWire(spec, value.toInt(), explicitPresence)
        override fun encodeInt(value: Int) = encodeIntWithWire(spec, value, explicitPresence)
        override fun encodeLong(value: Long) = encodeLongWithWire(spec, value, explicitPresence)
        override fun encodeFloat(value: Float) {
            if (!explicitPresence && value.toRawBits() == 0) return
            emitField(spec.id) { it.writeFloat32(spec.id, value) }
        }
        override fun encodeDouble(value: Double) {
            if (!explicitPresence && value.toRawBits() == 0L) return
            emitField(spec.id) { it.writeFloat64(spec.id, value) }
        }
        override fun encodeChar(value: Char) {
            if (!explicitPresence && value.code == 0) return
            emitField(spec.id) { it.writeString(spec.id, value.toString()) }
        }
        override fun encodeString(value: String) {
            if (!explicitPresence && value.isEmpty()) return
            emitField(spec.id) { it.writeString(spec.id, value) }
        }
    }
}

private class ListElementCollector(
    private val elemDesc: SerialDescriptor,
    private val wireKind: WireKind,
    override val serializersModule: SerializersModule,
    private val deterministic: Boolean,
    private val collectValueMeta: Boolean,
    private val childSchemaDepth: Int,
    private val encodeDepth: Int = 1,
    private val onChildMeta: (SchemaMeta?) -> Unit,
) : AbstractEncoder() {
    val elemWireType: Int = resolveScalarWireType(elemDesc, wireKind)
    private val body = WireEncoder(64)
    var count: Int = 0
        private set

    fun payloadBytes(): ByteArray = body.toByteArray()

    override fun beginCollection(descriptor: SerialDescriptor, collectionSize: Int): CompositeEncoder = composite
    override fun beginStructure(descriptor: SerialDescriptor): CompositeEncoder = composite

    private val composite = object : CompositeEncoder {
        override val serializersModule: SerializersModule get() = this@ListElementCollector.serializersModule
        override fun endStructure(descriptor: SerialDescriptor) {}

        override fun encodeBooleanElement(descriptor: SerialDescriptor, index: Int, value: Boolean) {
            count++
            body.writeRawByte(if (value) 1 else 0)
        }

        override fun encodeByteElement(descriptor: SerialDescriptor, index: Int, value: Byte) = writeElementInt(value.toInt())
        override fun encodeShortElement(descriptor: SerialDescriptor, index: Int, value: Short) = writeElementInt(value.toInt())
        override fun encodeIntElement(descriptor: SerialDescriptor, index: Int, value: Int) = writeElementInt(value)
        override fun encodeLongElement(descriptor: SerialDescriptor, index: Int, value: Long) = writeElementLong(value)

        override fun encodeFloatElement(descriptor: SerialDescriptor, index: Int, value: Float) {
            count++
            body.writeInlineFixed32(value.toRawBits())
        }

        override fun encodeDoubleElement(descriptor: SerialDescriptor, index: Int, value: Double) {
            count++
            body.writeInlineFixed64(value.toRawBits())
        }

        override fun encodeCharElement(descriptor: SerialDescriptor, index: Int, value: Char) {
            count++
            body.writeStringElement(value.toString())
        }

        override fun encodeStringElement(descriptor: SerialDescriptor, index: Int, value: String) {
            count++
            body.writeStringElement(value)
        }

        override fun encodeInlineElement(descriptor: SerialDescriptor, index: Int): Encoder = InlineElemEncoder()

        override fun <T> encodeSerializableElement(
            descriptor: SerialDescriptor,
            index: Int,
            serializer: SerializationStrategy<T>,
            value: T,
        ) {
            encodeElemSerializable(serializer, value)
        }

        override fun <T : Any> encodeNullableSerializableElement(
            descriptor: SerialDescriptor,
            index: Int,
            serializer: SerializationStrategy<T>,
            value: T?,
        ) {
            if (value == null) throw OmniBufException("omnibuf: null elements are not supported in WireArray")
            encodeElemSerializable(serializer, value)
        }
    }

    private fun writeElementInt(v: Int) {
        count++
        when (elemWireType) {
            WireType.WIRE_UINT -> body.writeVarint(v.toLong() and 0xFFFF_FFFFL)
            WireType.WIRE_SINT -> body.writeVarint(PrefixVarint.encodeZigZag32(v))
            WireType.WIRE_FIXED32, WireType.WIRE_SFIXED32 -> body.writeInlineFixed32(v)
            WireType.WIRE_FIXED64 -> body.writeInlineFixed64(v.toLong() and 0xFFFF_FFFFL)
            WireType.WIRE_SFIXED64 -> body.writeInlineFixed64(v.toLong())
            else -> body.writeVarint(PrefixVarint.encodeZigZag32(v))
        }
    }

    private fun writeElementLong(v: Long) {
        count++
        when (elemWireType) {
            WireType.WIRE_UINT -> body.writeVarint(v)
            WireType.WIRE_SINT -> body.writeVarint(PrefixVarint.encodeZigZag64(v))
            WireType.WIRE_FIXED64, WireType.WIRE_SFIXED64 -> body.writeInlineFixed64(v)
            WireType.WIRE_FIXED32, WireType.WIRE_SFIXED32 -> body.writeInlineFixed32(v.toInt())
            else -> body.writeVarint(PrefixVarint.encodeZigZag64(v))
        }
    }

    private fun <T> encodeElemSerializable(
        serializer: SerializationStrategy<T>,
        value: T,
    ) {
        if (isByteArrayDescriptor(elemDesc)) {
            count++
            body.writeBytesElement(value as ByteArray)
            return
        }
        if (unsignedInlineKind(elemDesc) != null) {
            serializer.serialize(InlineElemEncoder(), value)
            return
        }
        when (elemDesc.kind) {
            SerialKind.ENUM -> {
                serializer.serialize(EnumElemEncoder(), value)
            }
            StructureKind.CLASS, StructureKind.OBJECT -> {
                if (encodeDepth + 1 > WireDecoder.MAX_CONTAINER_DEPTH) {
                    throw OmniBufException(
                        "omnibuf: container nesting depth ${encodeDepth + 1} exceeds MaxNestingDepth (${WireDecoder.MAX_CONTAINER_DEPTH})"
                    )
                }
                count++
                val token = body.beginInlineSubMsgFast()
                val subRoot = RootMessageEncoder(
                    body,
                    serializersModule,
                    deterministic,
                    collectValueMeta && childSchemaDepth + 1 <= WireDecoder.MAX_CONTAINER_DEPTH,
                    childSchemaDepth,
                    encodeDepth + 1,
                )
                serializer.serialize(subRoot, value)
                body.endContainerAt(token)
                onChildMeta(subRoot.builtValueMeta)
            }
            StructureKind.LIST -> {
                if (encodeDepth + 1 > WireDecoder.MAX_CONTAINER_DEPTH) {
                    throw OmniBufException(
                        "omnibuf: container nesting depth ${encodeDepth + 1} exceeds MaxNestingDepth (${WireDecoder.MAX_CONTAINER_DEPTH})"
                    )
                }
                count++
                val nested = ListElementCollector(
                    elemDesc.getElementDescriptor(0),
                    WireKind.DEFAULT,
                    serializersModule,
                    deterministic,
                    collectValueMeta,
                    childSchemaDepth,
                    encodeDepth + 1,
                    onChildMeta,
                )
                serializer.serialize(nested, value)
                val token = body.beginInlineTypedArrayFast(nested.elemWireType, nested.count)
                body.writeRawBytes(nested.payloadBytes())
                body.endContainerAt(token)
            }
            StructureKind.MAP -> {
                if (encodeDepth + 1 > WireDecoder.MAX_CONTAINER_DEPTH) {
                    throw OmniBufException(
                        "omnibuf: container nesting depth ${encodeDepth + 1} exceeds MaxNestingDepth (${WireDecoder.MAX_CONTAINER_DEPTH})"
                    )
                }
                count++
                val nested = MapEntryCollector(
                    elemDesc.getElementDescriptor(0),
                    elemDesc.getElementDescriptor(1),
                    WireKind.DEFAULT,
                    serializersModule,
                    deterministic,
                    collectValueMeta,
                    childSchemaDepth,
                    encodeDepth + 1,
                    onChildMeta,
                )
                serializer.serialize(nested, value)
                nested.writeInlineMap(body)
            }
            else -> {
                serializer.serialize(PrimitiveElemEncoder(), value)
            }
        }
    }

    private inner class PrimitiveElemEncoder : AbstractEncoder() {
        override val serializersModule: SerializersModule get() = this@ListElementCollector.serializersModule
        override fun encodeInline(descriptor: SerialDescriptor): Encoder = this
        override fun encodeBoolean(value: Boolean) {
            count++
            body.writeRawByte(if (value) 1 else 0)
        }
        override fun encodeByte(value: Byte) = writeElementInt(value.toInt())
        override fun encodeShort(value: Short) = writeElementInt(value.toInt())
        override fun encodeInt(value: Int) = writeElementInt(value)
        override fun encodeLong(value: Long) = writeElementLong(value)
        override fun encodeFloat(value: Float) {
            count++
            body.writeInlineFixed32(value.toRawBits())
        }
        override fun encodeDouble(value: Double) {
            count++
            body.writeInlineFixed64(value.toRawBits())
        }
        override fun encodeChar(value: Char) {
            count++
            body.writeStringElement(value.toString())
        }
        override fun encodeString(value: String) {
            count++
            body.writeStringElement(value)
        }
        override fun encodeEnum(enumDescriptor: SerialDescriptor, index: Int) {
            count++
            body.writeVarint(PrefixVarint.encodeZigZag32(index))
        }
    }

    private inner class InlineElemEncoder : AbstractEncoder() {
        override val serializersModule: SerializersModule get() = this@ListElementCollector.serializersModule
        override fun encodeInline(descriptor: SerialDescriptor): Encoder = this
        override fun encodeByte(value: Byte) = writeElementInt(value.toInt() and 0xFF)
        override fun encodeShort(value: Short) = writeElementInt(value.toInt() and 0xFFFF)
        override fun encodeInt(value: Int) = writeElementInt(value)
        override fun encodeLong(value: Long) = writeElementLong(value)
    }

    private inner class EnumElemEncoder : AbstractEncoder() {
        override val serializersModule: SerializersModule get() = this@ListElementCollector.serializersModule
        override fun encodeEnum(enumDescriptor: SerialDescriptor, index: Int) {
            count++
            body.writeVarint(PrefixVarint.encodeZigZag32(index))
        }
    }
}

private class MapEntryCollector(
    private val keyDesc: SerialDescriptor,
    private val valDesc: SerialDescriptor,
    private val valueWireKind: WireKind,
    override val serializersModule: SerializersModule,
    private val deterministic: Boolean,
    private val collectValueMeta: Boolean,
    private val childSchemaDepth: Int,
    private val encodeDepth: Int = 1,
    private val onChildMeta: (SchemaMeta?) -> Unit,
) : AbstractEncoder() {
    val keyWireType: Int = resolveScalarWireType(keyDesc, WireKind.DEFAULT)
    val valWireType: Int = resolveScalarWireType(valDesc, valueWireKind)
    val entries: MutableList<Pair<Pair<Any?, ByteArray>, ByteArray>> = ArrayList()

    private var pendingKeyObj: Any? = null
    private var pendingKeyBytes: ByteArray? = null

    init {
        if (!WireType.isValidMapKeyWireType(keyWireType)) {
            throw OmniBufException("omnibuf: unsupported map key wire type ${WireType.nameOf(keyWireType)}")
        }
    }

    override fun beginCollection(descriptor: SerialDescriptor, collectionSize: Int): CompositeEncoder = composite
    override fun beginStructure(descriptor: SerialDescriptor): CompositeEncoder = composite

    private val composite = object : CompositeEncoder {
        override val serializersModule: SerializersModule get() = this@MapEntryCollector.serializersModule
        override fun endStructure(descriptor: SerialDescriptor) {}

        override fun encodeBooleanElement(descriptor: SerialDescriptor, index: Int, value: Boolean) {
            val b = byteArrayOf(if (value) 1 else 0)
            if (index % 2 == 0) recordKey(value, b) else recordVal(b)
        }

        override fun encodeByteElement(descriptor: SerialDescriptor, index: Int, value: Byte) {
            if (index % 2 == 0) encodeKeyInt(value.toInt()) else encodeValInt(value.toInt())
        }

        override fun encodeShortElement(descriptor: SerialDescriptor, index: Int, value: Short) {
            if (index % 2 == 0) encodeKeyInt(value.toInt()) else encodeValInt(value.toInt())
        }

        override fun encodeIntElement(descriptor: SerialDescriptor, index: Int, value: Int) {
            if (index % 2 == 0) encodeKeyInt(value) else encodeValInt(value)
        }

        override fun encodeLongElement(descriptor: SerialDescriptor, index: Int, value: Long) {
            if (index % 2 == 0) encodeKeyLong(value) else encodeValLong(value)
        }

        override fun encodeFloatElement(descriptor: SerialDescriptor, index: Int, value: Float) {
            val enc = WireEncoder(8)
            enc.writeInlineFixed32(value.toRawBits())
            recordVal(enc.toByteArray())
        }

        override fun encodeDoubleElement(descriptor: SerialDescriptor, index: Int, value: Double) {
            val enc = WireEncoder(12)
            enc.writeInlineFixed64(value.toRawBits())
            recordVal(enc.toByteArray())
        }

        override fun encodeCharElement(descriptor: SerialDescriptor, index: Int, value: Char) {
            encodeStringElement(descriptor, index, value.toString())
        }

        override fun encodeStringElement(descriptor: SerialDescriptor, index: Int, value: String) {
            val enc = WireEncoder(value.length + 8)
            enc.writeStringElement(value)
            if (index % 2 == 0) recordKey(value, enc.toByteArray()) else recordVal(enc.toByteArray())
        }

        override fun encodeInlineElement(descriptor: SerialDescriptor, index: Int): Encoder =
            InlineMapEncoder(isKey = index % 2 == 0)

        override fun <T> encodeSerializableElement(
            descriptor: SerialDescriptor,
            index: Int,
            serializer: SerializationStrategy<T>,
            value: T,
        ) {
            encodeMapElemSerializable(index % 2 == 0, serializer, value)
        }

        override fun <T : Any> encodeNullableSerializableElement(
            descriptor: SerialDescriptor,
            index: Int,
            serializer: SerializationStrategy<T>,
            value: T?,
        ) {
            if (value == null) throw OmniBufException("omnibuf: null keys/values are not supported in WireMap")
            encodeMapElemSerializable(index % 2 == 0, serializer, value)
        }
    }

    private fun recordKey(obj: Any?, bytes: ByteArray) {
        pendingKeyObj = obj
        pendingKeyBytes = bytes
    }

    private fun recordVal(valBytes: ByteArray) {
        val kBytes = pendingKeyBytes ?: throw OmniBufException("omnibuf: map value encoded before key")
        entries.add((pendingKeyObj to kBytes) to valBytes)
        pendingKeyObj = null
        pendingKeyBytes = null
    }

    private fun encodeKeyInt(v: Int) {
        val enc = WireEncoder(16)
        val sortObj: Any = when (keyWireType) {
            WireType.WIRE_UINT -> {
                enc.writeVarint(v.toLong() and 0xFFFF_FFFFL)
                (v.toLong() and 0xFFFF_FFFFL).toULong()
            }
            WireType.WIRE_SINT -> {
                enc.writeVarint(PrefixVarint.encodeZigZag32(v))
                v.toLong()
            }
            WireType.WIRE_FIXED32 -> {
                enc.writeInlineFixed32(v)
                v.toUInt()
            }
            WireType.WIRE_SFIXED32 -> {
                enc.writeInlineFixed32(v)
                v
            }
            else -> {
                enc.writeVarint(PrefixVarint.encodeZigZag32(v))
                v.toLong()
            }
        }
        recordKey(sortObj, enc.toByteArray())
    }

    private fun encodeKeyLong(v: Long) {
        val enc = WireEncoder(16)
        val sortObj: Any = when (keyWireType) {
            WireType.WIRE_UINT -> {
                enc.writeVarint(v)
                v.toULong()
            }
            WireType.WIRE_SINT -> {
                enc.writeVarint(PrefixVarint.encodeZigZag64(v))
                v
            }
            WireType.WIRE_FIXED64 -> {
                enc.writeInlineFixed64(v)
                v.toULong()
            }
            WireType.WIRE_SFIXED64 -> {
                enc.writeInlineFixed64(v)
                v
            }
            else -> {
                enc.writeVarint(PrefixVarint.encodeZigZag64(v))
                v
            }
        }
        recordKey(sortObj, enc.toByteArray())
    }

    private fun encodeValInt(v: Int) {
        val enc = WireEncoder(16)
        when (valWireType) {
            WireType.WIRE_UINT -> enc.writeVarint(v.toLong() and 0xFFFF_FFFFL)
            WireType.WIRE_SINT -> enc.writeVarint(PrefixVarint.encodeZigZag32(v))
            WireType.WIRE_FIXED32, WireType.WIRE_SFIXED32 -> enc.writeInlineFixed32(v)
            WireType.WIRE_FIXED64 -> enc.writeInlineFixed64(v.toLong() and 0xFFFF_FFFFL)
            WireType.WIRE_SFIXED64 -> enc.writeInlineFixed64(v.toLong())
            else -> enc.writeVarint(PrefixVarint.encodeZigZag32(v))
        }
        recordVal(enc.toByteArray())
    }

    private fun encodeValLong(v: Long) {
        val enc = WireEncoder(16)
        when (valWireType) {
            WireType.WIRE_UINT -> enc.writeVarint(v)
            WireType.WIRE_SINT -> enc.writeVarint(PrefixVarint.encodeZigZag64(v))
            WireType.WIRE_FIXED64, WireType.WIRE_SFIXED64 -> enc.writeInlineFixed64(v)
            WireType.WIRE_FIXED32, WireType.WIRE_SFIXED32 -> enc.writeInlineFixed32(v.toInt())
            else -> enc.writeVarint(PrefixVarint.encodeZigZag64(v))
        }
        recordVal(enc.toByteArray())
    }

    private fun <T> encodeMapElemSerializable(
        isKey: Boolean,
        serializer: SerializationStrategy<T>,
        value: T,
    ) {
        val targetDesc = if (isKey) keyDesc else valDesc
        if (unsignedInlineKind(targetDesc) != null) {
            serializer.serialize(InlineMapEncoder(isKey), value)
            return
        }
        if (isKey) {
            serializer.serialize(PrimitiveMapEncoder(isKey = true), value)
            return
        }
        if (isByteArrayDescriptor(valDesc)) {
            val enc = WireEncoder(32)
            enc.writeBytesElement(value as ByteArray)
            recordVal(enc.toByteArray())
            return
        }
        when (valDesc.kind) {
            SerialKind.ENUM -> {
                val enc = WireEncoder(8)
                serializer.serialize(object : AbstractEncoder() {
                    override val serializersModule: SerializersModule get() = this@MapEntryCollector.serializersModule
                    override fun encodeEnum(enumDescriptor: SerialDescriptor, index: Int) {
                        enc.writeVarint(PrefixVarint.encodeZigZag32(index))
                    }
                }, value)
                recordVal(enc.toByteArray())
            }
            StructureKind.CLASS, StructureKind.OBJECT -> {
                if (encodeDepth + 1 > WireDecoder.MAX_CONTAINER_DEPTH) {
                    throw OmniBufException(
                        "omnibuf: container nesting depth ${encodeDepth + 1} exceeds MaxNestingDepth (${WireDecoder.MAX_CONTAINER_DEPTH})"
                    )
                }
                val enc = WireEncoder(64)
                val token = enc.beginInlineSubMsgFast()
                val subRoot = RootMessageEncoder(
                    enc,
                    serializersModule,
                    deterministic,
                    collectValueMeta && childSchemaDepth + 1 <= WireDecoder.MAX_CONTAINER_DEPTH,
                    childSchemaDepth,
                    encodeDepth + 1,
                )
                serializer.serialize(subRoot, value)
                enc.endContainerAt(token)
                onChildMeta(subRoot.builtValueMeta)
                recordVal(enc.toByteArray())
            }
            StructureKind.LIST -> {
                if (encodeDepth + 1 > WireDecoder.MAX_CONTAINER_DEPTH) {
                    throw OmniBufException(
                        "omnibuf: container nesting depth ${encodeDepth + 1} exceeds MaxNestingDepth (${WireDecoder.MAX_CONTAINER_DEPTH})"
                    )
                }
                val nested = ListElementCollector(
                    valDesc.getElementDescriptor(0),
                    WireKind.DEFAULT,
                    serializersModule,
                    deterministic,
                    collectValueMeta,
                    childSchemaDepth,
                    encodeDepth + 1,
                    onChildMeta,
                )
                serializer.serialize(nested, value)
                val enc = WireEncoder(64)
                val token = enc.beginInlineTypedArrayFast(nested.elemWireType, nested.count)
                enc.writeRawBytes(nested.payloadBytes())
                enc.endContainerAt(token)
                recordVal(enc.toByteArray())
            }
            StructureKind.MAP -> {
                if (encodeDepth + 1 > WireDecoder.MAX_CONTAINER_DEPTH) {
                    throw OmniBufException(
                        "omnibuf: container nesting depth ${encodeDepth + 1} exceeds MaxNestingDepth (${WireDecoder.MAX_CONTAINER_DEPTH})"
                    )
                }
                val nested = MapEntryCollector(
                    valDesc.getElementDescriptor(0),
                    valDesc.getElementDescriptor(1),
                    WireKind.DEFAULT,
                    serializersModule,
                    deterministic,
                    collectValueMeta,
                    childSchemaDepth,
                    encodeDepth + 1,
                    onChildMeta,
                )
                serializer.serialize(nested, value)
                val enc = WireEncoder(64)
                nested.writeInlineMap(enc)
                recordVal(enc.toByteArray())
            }
            else -> {
                serializer.serialize(PrimitiveMapEncoder(isKey = false), value)
            }
        }
    }

    private inner class PrimitiveMapEncoder(private val isKey: Boolean) : AbstractEncoder() {
        override val serializersModule: SerializersModule get() = this@MapEntryCollector.serializersModule
        override fun encodeInline(descriptor: SerialDescriptor): Encoder = this
        override fun encodeBoolean(value: Boolean) {
            val b = byteArrayOf(if (value) 1 else 0)
            if (isKey) recordKey(value, b) else recordVal(b)
        }
        override fun encodeByte(value: Byte) {
            if (isKey) encodeKeyInt(value.toInt()) else encodeValInt(value.toInt())
        }
        override fun encodeShort(value: Short) {
            if (isKey) encodeKeyInt(value.toInt()) else encodeValInt(value.toInt())
        }
        override fun encodeInt(value: Int) {
            if (isKey) encodeKeyInt(value) else encodeValInt(value)
        }
        override fun encodeLong(value: Long) {
            if (isKey) encodeKeyLong(value) else encodeValLong(value)
        }
        override fun encodeFloat(value: Float) {
            val enc = WireEncoder(8)
            enc.writeInlineFixed32(value.toRawBits())
            recordVal(enc.toByteArray())
        }
        override fun encodeDouble(value: Double) {
            val enc = WireEncoder(12)
            enc.writeInlineFixed64(value.toRawBits())
            recordVal(enc.toByteArray())
        }
        override fun encodeChar(value: Char) = encodeString(value.toString())
        override fun encodeString(value: String) {
            val enc = WireEncoder(value.length + 8)
            enc.writeStringElement(value)
            if (isKey) recordKey(value, enc.toByteArray()) else recordVal(enc.toByteArray())
        }
        override fun encodeEnum(enumDescriptor: SerialDescriptor, index: Int) {
            encodeValInt(index)
        }
    }

    fun writeFieldMap(enc: WireEncoder, fieldId: Int) {
        val ordered = orderedEntries()
        val token = enc.beginTypedMapFast(fieldId, keyWireType, valWireType, ordered.size)
        for ((kPair, vBytes) in ordered) {
            enc.writeRawBytes(kPair.second)
            enc.writeRawBytes(vBytes)
        }
        enc.endContainerAt(token)
    }

    fun writeInlineMap(enc: WireEncoder) {
        val ordered = orderedEntries()
        val token = enc.beginInlineTypedMapFast(keyWireType, valWireType, ordered.size)
        for ((kPair, vBytes) in ordered) {
            enc.writeRawBytes(kPair.second)
            enc.writeRawBytes(vBytes)
        }
        enc.endContainerAt(token)
    }

    private fun orderedEntries(): List<Pair<Pair<Any?, ByteArray>, ByteArray>> {
        if (!deterministic || entries.size <= 1) return entries
        return entries.sortedWith { a, b ->
            WireEncoder.compareMapKeys(a.first.first, b.first.first, keyWireType)
        }
    }

    private inner class InlineMapEncoder(private val isKey: Boolean) : AbstractEncoder() {
        override val serializersModule: SerializersModule get() = this@MapEntryCollector.serializersModule
        override fun encodeInline(descriptor: SerialDescriptor): Encoder = this
        override fun encodeByte(value: Byte) {
            if (isKey) encodeKeyInt(value.toInt() and 0xFF) else encodeValInt(value.toInt() and 0xFF)
        }
        override fun encodeShort(value: Short) {
            if (isKey) encodeKeyInt(value.toInt() and 0xFFFF) else encodeValInt(value.toInt() and 0xFFFF)
        }
        override fun encodeInt(value: Int) {
            if (isKey) encodeKeyInt(value) else encodeValInt(value)
        }
        override fun encodeLong(value: Long) {
            if (isKey) encodeKeyLong(value) else encodeValLong(value)
        }
    }
}

// ============================================================================
// Decoding (Supports Concatenation, Out-of-Order, Merging & Full Validation)
// ============================================================================

private class DecodedFieldOccurrence(
    val spec: FieldSpec,
    var scalarWireType: Int = 0,
    var scalarStart: Int = 0,
    var scalarEnd: Int = 0,
    var slices: MutableList<WireDecoder.Slice>? = null,
)

private class MessageSliceDecoder(
    private val data: ByteArray,
    private val offset: Int,
    private val length: Int,
    private val depth: Int,
    private val opts: UnmarshalOptions,
    override val serializersModule: SerializersModule,
) : AbstractDecoder() {

    override fun decodeElementIndex(descriptor: SerialDescriptor): Int = CompositeDecoder.DECODE_DONE

    override fun beginStructure(descriptor: SerialDescriptor): CompositeDecoder {
        if (depth > opts.maxNestingDepth) {
            throw OmniBufException("omnibuf: nesting depth $depth exceeds MaxNestingDepth (${opts.maxNestingDepth})")
        }
        val specs = extractFieldSpecs(descriptor)
        val byId = HashMap<Int, FieldSpec>(specs.size * 2)
        for (s in specs) byId[s.id] = s

        val found = LinkedHashMap<Int, DecodedFieldOccurrence>()
        var pos = offset
        val end = offset + length

        while (pos < end) {
            val tagDec = PrefixVarint.decode(data, pos, end)
            val tag = tagDec.value
            val fnum64 = tag ushr 4
            if (fnum64.toULong() > WireType.MAX_FIELD_NUMBER.toULong()) {
                throw OmniBufException("omnibuf: field number out of range: ${fnum64.toULong()}")
            }
            pos += tagDec.bytesRead
            val fnum = fnum64.toInt()
            val wt = (tag and 0x0FL).toInt()

            if (fnum == 0) {
                if (wt != WireType.WIRE_SUB_MSG) throw OmniBufException("omnibuf: Field #0 requires WireSubMsg")
                val s = WireDecoder.readLengthSlice(data, pos, end, 0)
                SchemaMeta.decode(data, s.offset, s.length, depth + 1, opts.maxNestingDepth, opts.maxCollectionElements)
                pos = s.end
                continue
            }

            val spec = byId[fnum]
            if (spec == null || !matchesWireType(spec.wireType, wt)) {
                pos = WireDecoder.validateValue(data, pos, end, wt, depth, opts.maxNestingDepth, opts.maxCollectionElements)
                continue
            }

            when (spec.wireType) {
                WireType.WIRE_SUB_MSG -> {
                    val s = WireDecoder.readLengthSlice(data, pos, end, 0)
                    pos = s.end
                    val occ = found.getOrPut(spec.index) { DecodedFieldOccurrence(spec, slices = ArrayList(1)) }
                    occ.slices!!.add(s)
                }
                WireType.WIRE_ARRAY -> {
                    if (depth + 1 > opts.maxNestingDepth) {
                        throw OmniBufException("omnibuf: WireArray exceeds MaxNestingDepth (${opts.maxNestingDepth})")
                    }
                    val s = WireDecoder.readLengthSlice(data, pos, end, 2)
                    pos = s.end
                    val occ = found.getOrPut(spec.index) { DecodedFieldOccurrence(spec, slices = ArrayList(1)) }
                    occ.slices!!.add(s)
                }
                WireType.WIRE_MAP -> {
                    if (depth + 1 > opts.maxNestingDepth) {
                        throw OmniBufException("omnibuf: WireMap exceeds MaxNestingDepth (${opts.maxNestingDepth})")
                    }
                    val s = WireDecoder.readLengthSlice(data, pos, end, 3)
                    pos = s.end
                    val occ = found.getOrPut(spec.index) { DecodedFieldOccurrence(spec, slices = ArrayList(1)) }
                    occ.slices!!.add(s)
                }
                else -> {
                    val valStart = pos
                    val nextPos = WireDecoder.validateValue(data, pos, end, wt, depth, opts.maxNestingDepth, opts.maxCollectionElements)
                    val occ = found.getOrPut(spec.index) { DecodedFieldOccurrence(spec) }
                    occ.scalarWireType = wt
                    occ.scalarStart = valStart
                    occ.scalarEnd = nextPos
                    pos = nextPos
                }
            }
        }

        return MessageCompositeDecoder(data, found.values.toList(), depth, opts, serializersModule)
    }

    private fun matchesWireType(expected: Int, actual: Int): Boolean {
        if (expected == WireType.WIRE_BOOL_FALSE) {
            return actual == WireType.WIRE_BOOL_FALSE || actual == WireType.WIRE_BOOL_TRUE
        }
        return expected == actual
    }
}

private class MessageCompositeDecoder(
    private val data: ByteArray,
    private val occurrences: List<DecodedFieldOccurrence>,
    private val depth: Int,
    private val opts: UnmarshalOptions,
    override val serializersModule: SerializersModule,
) : AbstractDecoder() {

    private var cursor: Int = 0
    private var currentOcc: DecodedFieldOccurrence? = null

    override fun decodeElementIndex(descriptor: SerialDescriptor): Int {
        if (cursor >= occurrences.size) return CompositeDecoder.DECODE_DONE
        val occ = occurrences[cursor++]
        currentOcc = occ
        return occ.spec.index
    }

    private fun occ(): DecodedFieldOccurrence =
        currentOcc ?: throw OmniBufException("omnibuf: decoder accessed without active field")

    override fun decodeBoolean(): Boolean = occ().scalarWireType == WireType.WIRE_BOOL_TRUE

    override fun decodeByte(): Byte = decodeInt().toByte()
    override fun decodeShort(): Short = decodeInt().toShort()

    override fun decodeInt(): Int {
        val o = occ()
        return when (o.scalarWireType) {
            WireType.WIRE_UINT -> PrefixVarint.decode(data, o.scalarStart, o.scalarEnd).value.toInt()
            WireType.WIRE_SINT -> PrefixVarint.decodeZigZag32(PrefixVarint.decode(data, o.scalarStart, o.scalarEnd).value)
            WireType.WIRE_FIXED32, WireType.WIRE_SFIXED32 -> PrefixVarint.getIntLE(data, o.scalarStart)
            WireType.WIRE_FIXED64, WireType.WIRE_SFIXED64 -> PrefixVarint.getLongLE(data, o.scalarStart).toInt()
            else -> throw OmniBufException("omnibuf: unexpected int wire type ${o.scalarWireType}")
        }
    }

    override fun decodeLong(): Long {
        val o = occ()
        return when (o.scalarWireType) {
            WireType.WIRE_UINT -> PrefixVarint.decode(data, o.scalarStart, o.scalarEnd).value
            WireType.WIRE_SINT -> PrefixVarint.decodeZigZag64(PrefixVarint.decode(data, o.scalarStart, o.scalarEnd).value)
            WireType.WIRE_FIXED64, WireType.WIRE_SFIXED64 -> PrefixVarint.getLongLE(data, o.scalarStart)
            WireType.WIRE_FIXED32 -> PrefixVarint.getIntLE(data, o.scalarStart).toLong() and 0xFFFF_FFFFL
            WireType.WIRE_SFIXED32 -> PrefixVarint.getIntLE(data, o.scalarStart).toLong()
            else -> throw OmniBufException("omnibuf: unexpected long wire type ${o.scalarWireType}")
        }
    }

    override fun decodeFloat(): Float = Float.fromBits(PrefixVarint.getIntLE(data, occ().scalarStart))
    override fun decodeDouble(): Double = Double.fromBits(PrefixVarint.getLongLE(data, occ().scalarStart))

    override fun decodeChar(): Char {
        val s = decodeString()
        return if (s.isEmpty()) '\u0000' else s[0]
    }

    override fun decodeString(): String {
        val o = occ()
        val s = WireDecoder.readLengthSlice(data, o.scalarStart, o.scalarEnd, 0)
        return Utf8Codec.decodeStrict(data, s.offset, s.length)
    }

    override fun decodeEnum(enumDescriptor: SerialDescriptor): Int {
        val num = decodeInt()
        if (num < 0 || num >= enumDescriptor.elementsCount) {
            throw OmniBufException("omnibuf: enum value $num out of range for ${enumDescriptor.serialName}")
        }
        return num
    }

    override fun decodeInline(descriptor: SerialDescriptor): Decoder = this

    override fun decodeNotNullMark(): Boolean = true

    override fun <T> decodeSerializableValue(deserializer: DeserializationStrategy<T>): T {
        val o = occ()
        val elemDesc = o.spec.descriptor
        if (isByteArrayDescriptor(elemDesc)) {
            val s = WireDecoder.readLengthSlice(data, o.scalarStart, o.scalarEnd, 0)
            @Suppress("UNCHECKED_CAST")
            return (if (s.length == 0) ByteArray(0) else data.copyOfRange(s.offset, s.end)) as T
        }
        if (unsignedInlineKind(elemDesc) != null) {
            return deserializer.deserialize(this)
        }
        return when (elemDesc.kind) {
            StructureKind.CLASS, StructureKind.OBJECT -> {
                val slices = o.slices!!
                if (slices.size == 1) {
                    val s = slices[0]
                    val subDec = MessageSliceDecoder(data, s.offset, s.length, depth + 1, opts, serializersModule)
                    deserializer.deserialize(subDec)
                } else {
                    var total = 0L
                    for (s in slices) {
                        WireDecoder.validateMessage(data, s.offset, s.length, depth + 1, opts.maxNestingDepth, opts.maxCollectionElements)
                        total += s.length
                        if (total > opts.maxMessageBytes) {
                            throw OmniBufException("omnibuf: merged sub-message exceeds maxMessageBytes")
                        }
                    }
                    val merged = ByteArray(total.toInt())
                    var dst = 0
                    for (s in slices) {
                        if (s.length > 0) {
                            data.copyInto(merged, dst, s.offset, s.end)
                            dst += s.length
                        }
                    }
                    val subDec = MessageSliceDecoder(merged, 0, merged.size, depth + 1, opts, serializersModule)
                    deserializer.deserialize(subDec)
                }
            }
            StructureKind.LIST -> {
                val listDec = ListSegmentsDecoder(
                    data,
                    o.slices!!,
                    elemDesc.getElementDescriptor(0),
                    o.spec.wireKind,
                    depth + 1,
                    opts,
                    serializersModule,
                )
                deserializer.deserialize(listDec)
            }
            StructureKind.MAP -> {
                val mapDec = MapSegmentsDecoder(
                    data,
                    o.slices!!,
                    elemDesc.getElementDescriptor(0),
                    elemDesc.getElementDescriptor(1),
                    o.spec.wireKind,
                    depth + 1,
                    opts,
                    serializersModule,
                )
                deserializer.deserialize(mapDec)
            }
            else -> deserializer.deserialize(this)
        }
    }
}

private class ListSegmentsDecoder(
    private val data: ByteArray,
    segments: List<WireDecoder.Slice>,
    private val elemDesc: SerialDescriptor,
    private val wireKind: WireKind,
    private val arrayDepth: Int,
    private val opts: UnmarshalOptions,
    override val serializersModule: SerializersModule,
) : AbstractDecoder() {
    private val expectedElemWT: Int = resolveScalarWireType(elemDesc, wireKind)
    private val headers: List<WireDecoder.ArrayHeader>
    private val totalCount: Int
    private var segIdx: Int = 0
    private var elemInSeg: Int = 0
    private var globalIdx: Int = 0
    private var pos: Int = 0
    private var segEnd: Int = 0

    init {
        var total = 0L
        val hdrs = ArrayList<WireDecoder.ArrayHeader>(segments.size)
        for (seg in segments) {
            val hdr = WireDecoder.parseArrayHeader(data, seg.offset, seg.end, opts.maxCollectionElements)
            if (hdr.elemWireType != expectedElemWT) {
                throw OmniBufException(
                    "omnibuf: WireArray element type mismatch: expected ${WireType.nameOf(expectedElemWT)}, got ${WireType.nameOf(hdr.elemWireType)}"
                )
            }
            total += hdr.count
            if (total > opts.maxCollectionElements) {
                throw OmniBufException("omnibuf: accumulated WireArray count exceeds maxCollectionElements")
            }
            if (hdr.count > 0) {
                hdrs.add(hdr)
            }
        }
        headers = hdrs
        totalCount = total.toInt()
        if (headers.isNotEmpty()) {
            pos = headers[0].payloadStart
            segEnd = headers[0].payloadEnd
        }
    }

    override fun beginStructure(descriptor: SerialDescriptor): CompositeDecoder = this

    override fun decodeElementIndex(descriptor: SerialDescriptor): Int {
        if (globalIdx >= totalCount) {
            if (headers.isNotEmpty() && pos != segEnd) {
                throw OmniBufException("omnibuf: WireArray has trailing payload bytes")
            }
            return CompositeDecoder.DECODE_DONE
        }
        while (segIdx < headers.size && elemInSeg >= headers[segIdx].count) {
            if (pos != segEnd) throw OmniBufException("omnibuf: WireArray has trailing payload bytes")
            segIdx++
            elemInSeg = 0
            if (segIdx < headers.size) {
                pos = headers[segIdx].payloadStart
                segEnd = headers[segIdx].payloadEnd
            }
        }
        elemInSeg++
        return globalIdx++
    }

    override fun decodeInline(descriptor: SerialDescriptor): Decoder = this

    override fun decodeBoolean(): Boolean {
        if (pos >= segEnd) throw OmniBufException("omnibuf: truncated boolean in WireArray")
        val b = data[pos++].toInt() and 0xFF
        if (b > 1) throw OmniBufException("omnibuf: invalid boolean byte in WireArray: $b")
        return b == 1
    }

    override fun decodeByte(): Byte = decodeInt().toByte()
    override fun decodeShort(): Short = decodeInt().toShort()

    override fun decodeInt(): Int = when (expectedElemWT) {
        WireType.WIRE_UINT -> {
            val d = PrefixVarint.decode(data, pos, segEnd)
            pos += d.bytesRead
            d.value.toInt()
        }
        WireType.WIRE_SINT -> {
            val d = PrefixVarint.decode(data, pos, segEnd)
            pos += d.bytesRead
            PrefixVarint.decodeZigZag32(d.value)
        }
        WireType.WIRE_FIXED32, WireType.WIRE_SFIXED32 -> {
            if (segEnd - pos < 4) throw OmniBufException("omnibuf: truncated fixed32 in WireArray")
            val v = PrefixVarint.getIntLE(data, pos)
            pos += 4
            v
        }
        WireType.WIRE_FIXED64, WireType.WIRE_SFIXED64 -> {
            if (segEnd - pos < 8) throw OmniBufException("omnibuf: truncated fixed64 in WireArray")
            val v = PrefixVarint.getLongLE(data, pos).toInt()
            pos += 8
            v
        }
        else -> throw OmniBufException("omnibuf: unexpected WireArray int element type $expectedElemWT")
    }

    override fun decodeLong(): Long = when (expectedElemWT) {
        WireType.WIRE_UINT -> {
            val d = PrefixVarint.decode(data, pos, segEnd)
            pos += d.bytesRead
            d.value
        }
        WireType.WIRE_SINT -> {
            val d = PrefixVarint.decode(data, pos, segEnd)
            pos += d.bytesRead
            PrefixVarint.decodeZigZag64(d.value)
        }
        WireType.WIRE_FIXED64, WireType.WIRE_SFIXED64 -> {
            if (segEnd - pos < 8) throw OmniBufException("omnibuf: truncated fixed64 in WireArray")
            val v = PrefixVarint.getLongLE(data, pos)
            pos += 8
            v
        }
        WireType.WIRE_FIXED32 -> {
            if (segEnd - pos < 4) throw OmniBufException("omnibuf: truncated fixed32 in WireArray")
            val v = PrefixVarint.getIntLE(data, pos).toLong() and 0xFFFF_FFFFL
            pos += 4
            v
        }
        WireType.WIRE_SFIXED32 -> {
            if (segEnd - pos < 4) throw OmniBufException("omnibuf: truncated sfixed32 in WireArray")
            val v = PrefixVarint.getIntLE(data, pos).toLong()
            pos += 4
            v
        }
        else -> throw OmniBufException("omnibuf: unexpected WireArray long element type $expectedElemWT")
    }

    override fun decodeFloat(): Float {
        if (segEnd - pos < 4) throw OmniBufException("omnibuf: truncated float32 in WireArray")
        val v = Float.fromBits(PrefixVarint.getIntLE(data, pos))
        pos += 4
        return v
    }

    override fun decodeDouble(): Double {
        if (segEnd - pos < 8) throw OmniBufException("omnibuf: truncated float64 in WireArray")
        val v = Double.fromBits(PrefixVarint.getLongLE(data, pos))
        pos += 8
        return v
    }

    override fun decodeString(): String {
        val s = WireDecoder.readLengthSlice(data, pos, segEnd, 0)
        pos = s.end
        return Utf8Codec.decodeStrict(data, s.offset, s.length)
    }

    override fun decodeEnum(enumDescriptor: SerialDescriptor): Int {
        val num = decodeInt()
        if (num < 0 || num >= enumDescriptor.elementsCount) {
            throw OmniBufException("omnibuf: enum value $num out of range for ${enumDescriptor.serialName}")
        }
        return num
    }

    override fun <T> decodeSerializableValue(deserializer: DeserializationStrategy<T>): T {
        if (isByteArrayDescriptor(elemDesc)) {
            val s = WireDecoder.readLengthSlice(data, pos, segEnd, 0)
            pos = s.end
            @Suppress("UNCHECKED_CAST")
            return (if (s.length == 0) ByteArray(0) else data.copyOfRange(s.offset, s.end)) as T
        }
        if (unsignedInlineKind(elemDesc) != null) {
            return deserializer.deserialize(this)
        }
        return when (elemDesc.kind) {
            StructureKind.CLASS, StructureKind.OBJECT -> {
                val s = WireDecoder.readLengthSlice(data, pos, segEnd, 0)
                pos = s.end
                val subDec = MessageSliceDecoder(data, s.offset, s.length, arrayDepth + 1, opts, serializersModule)
                deserializer.deserialize(subDec)
            }
            StructureKind.LIST -> {
                if (arrayDepth + 1 > opts.maxNestingDepth) {
                    throw OmniBufException("omnibuf: nested WireArray exceeds MaxNestingDepth")
                }
                val s = WireDecoder.readLengthSlice(data, pos, segEnd, 2)
                pos = s.end
                val subDec = ListSegmentsDecoder(
                    data, listOf(s), elemDesc.getElementDescriptor(0), WireKind.DEFAULT,
                    arrayDepth + 1, opts, serializersModule,
                )
                deserializer.deserialize(subDec)
            }
            StructureKind.MAP -> {
                if (arrayDepth + 1 > opts.maxNestingDepth) {
                    throw OmniBufException("omnibuf: nested WireMap exceeds MaxNestingDepth")
                }
                val s = WireDecoder.readLengthSlice(data, pos, segEnd, 3)
                pos = s.end
                val subDec = MapSegmentsDecoder(
                    data, listOf(s), elemDesc.getElementDescriptor(0), elemDesc.getElementDescriptor(1),
                    WireKind.DEFAULT, arrayDepth + 1, opts, serializersModule,
                )
                deserializer.deserialize(subDec)
            }
            else -> deserializer.deserialize(this)
        }
    }
}

private class MapSegmentsDecoder(
    private val data: ByteArray,
    segments: List<WireDecoder.Slice>,
    private val keyDesc: SerialDescriptor,
    private val valDesc: SerialDescriptor,
    private val valueWireKind: WireKind,
    private val mapDepth: Int,
    private val opts: UnmarshalOptions,
    override val serializersModule: SerializersModule,
) : AbstractDecoder() {
    private val expectedKeyWT: Int = resolveScalarWireType(keyDesc, WireKind.DEFAULT)
    private val expectedValWT: Int = resolveScalarWireType(valDesc, valueWireKind)
    private val headers: List<WireDecoder.MapHeader>
    private val totalPairs: Int

    private var segIdx: Int = 0
    private var pairInSeg: Int = 0
    private var elemIndex: Int = 0 // 2*pairIdx for key, 2*pairIdx + 1 for value
    private var readingKey: Boolean = true
    private var pos: Int = 0
    private var segEnd: Int = 0

    init {
        var total = 0L
        val hdrs = ArrayList<WireDecoder.MapHeader>(segments.size)
        for (seg in segments) {
            val hdr = WireDecoder.parseMapHeader(data, seg.offset, seg.end, opts.maxCollectionElements)
            if (hdr.keyWireType != expectedKeyWT || hdr.valWireType != expectedValWT) {
                throw OmniBufException(
                    "omnibuf: WireMap type mismatch: expected ${WireType.nameOf(expectedKeyWT)}->${WireType.nameOf(expectedValWT)}, " +
                        "got ${WireType.nameOf(hdr.keyWireType)}->${WireType.nameOf(hdr.valWireType)}"
                )
            }
            total += hdr.count
            if (hdr.count > 0) hdrs.add(hdr)
        }
        headers = hdrs
        totalPairs = total.toInt()
        if (headers.isNotEmpty()) {
            pos = headers[0].payloadStart
            segEnd = headers[0].payloadEnd
        }
    }

    override fun beginStructure(descriptor: SerialDescriptor): CompositeDecoder = this

    override fun decodeElementIndex(descriptor: SerialDescriptor): Int {
        if (elemIndex >= totalPairs * 2) {
            if (headers.isNotEmpty() && pos != segEnd) {
                throw OmniBufException("omnibuf: WireMap has trailing payload bytes")
            }
            return CompositeDecoder.DECODE_DONE
        }
        val isKey = (elemIndex % 2) == 0
        readingKey = isKey
        if (isKey) {
            while (segIdx < headers.size && pairInSeg >= headers[segIdx].count) {
                if (pos != segEnd) throw OmniBufException("omnibuf: WireMap has trailing payload bytes")
                segIdx++
                pairInSeg = 0
                if (segIdx < headers.size) {
                    pos = headers[segIdx].payloadStart
                    segEnd = headers[segIdx].payloadEnd
                }
            }
            pairInSeg++
        }
        return elemIndex++
    }

    override fun decodeInline(descriptor: SerialDescriptor): Decoder = this

    private fun activeWT(): Int = if (readingKey) expectedKeyWT else expectedValWT

    override fun decodeBoolean(): Boolean {
        if (pos >= segEnd) throw OmniBufException("omnibuf: truncated boolean in WireMap")
        val b = data[pos++].toInt() and 0xFF
        if (b > 1) throw OmniBufException("omnibuf: invalid boolean byte in WireMap: $b")
        return b == 1
    }

    override fun decodeByte(): Byte = decodeInt().toByte()
    override fun decodeShort(): Short = decodeInt().toShort()

    override fun decodeInt(): Int = when (val wt = activeWT()) {
        WireType.WIRE_UINT -> {
            val d = PrefixVarint.decode(data, pos, segEnd)
            pos += d.bytesRead
            d.value.toInt()
        }
        WireType.WIRE_SINT -> {
            val d = PrefixVarint.decode(data, pos, segEnd)
            pos += d.bytesRead
            PrefixVarint.decodeZigZag32(d.value)
        }
        WireType.WIRE_FIXED32, WireType.WIRE_SFIXED32 -> {
            if (segEnd - pos < 4) throw OmniBufException("omnibuf: truncated fixed32 in WireMap")
            val v = PrefixVarint.getIntLE(data, pos)
            pos += 4
            v
        }
        WireType.WIRE_FIXED64, WireType.WIRE_SFIXED64 -> {
            if (segEnd - pos < 8) throw OmniBufException("omnibuf: truncated fixed64 in WireMap")
            val v = PrefixVarint.getLongLE(data, pos).toInt()
            pos += 8
            v
        }
        else -> throw OmniBufException("omnibuf: unexpected WireMap int type $wt")
    }

    override fun decodeLong(): Long = when (val wt = activeWT()) {
        WireType.WIRE_UINT -> {
            val d = PrefixVarint.decode(data, pos, segEnd)
            pos += d.bytesRead
            d.value
        }
        WireType.WIRE_SINT -> {
            val d = PrefixVarint.decode(data, pos, segEnd)
            pos += d.bytesRead
            PrefixVarint.decodeZigZag64(d.value)
        }
        WireType.WIRE_FIXED64, WireType.WIRE_SFIXED64 -> {
            if (segEnd - pos < 8) throw OmniBufException("omnibuf: truncated fixed64 in WireMap")
            val v = PrefixVarint.getLongLE(data, pos)
            pos += 8
            v
        }
        WireType.WIRE_FIXED32 -> {
            if (segEnd - pos < 4) throw OmniBufException("omnibuf: truncated fixed32 in WireMap")
            val v = PrefixVarint.getIntLE(data, pos).toLong() and 0xFFFF_FFFFL
            pos += 4
            v
        }
        WireType.WIRE_SFIXED32 -> {
            if (segEnd - pos < 4) throw OmniBufException("omnibuf: truncated sfixed32 in WireMap")
            val v = PrefixVarint.getIntLE(data, pos).toLong()
            pos += 4
            v
        }
        else -> throw OmniBufException("omnibuf: unexpected WireMap long type $wt")
    }

    override fun decodeFloat(): Float {
        if (segEnd - pos < 4) throw OmniBufException("omnibuf: truncated float32 in WireMap")
        val v = Float.fromBits(PrefixVarint.getIntLE(data, pos))
        pos += 4
        return v
    }

    override fun decodeDouble(): Double {
        if (segEnd - pos < 8) throw OmniBufException("omnibuf: truncated float64 in WireMap")
        val v = Double.fromBits(PrefixVarint.getLongLE(data, pos))
        pos += 8
        return v
    }

    override fun decodeString(): String {
        val s = WireDecoder.readLengthSlice(data, pos, segEnd, 0)
        pos = s.end
        return Utf8Codec.decodeStrict(data, s.offset, s.length)
    }

    override fun decodeEnum(enumDescriptor: SerialDescriptor): Int {
        val num = decodeInt()
        if (num < 0 || num >= enumDescriptor.elementsCount) {
            throw OmniBufException("omnibuf: enum value $num out of range for ${enumDescriptor.serialName}")
        }
        return num
    }

    override fun <T> decodeSerializableValue(deserializer: DeserializationStrategy<T>): T {
        val targetDesc = if (readingKey) keyDesc else valDesc
        if (unsignedInlineKind(targetDesc) != null) {
            return deserializer.deserialize(this)
        }
        if (isByteArrayDescriptor(targetDesc)) {
            val s = WireDecoder.readLengthSlice(data, pos, segEnd, 0)
            pos = s.end
            @Suppress("UNCHECKED_CAST")
            return (if (s.length == 0) ByteArray(0) else data.copyOfRange(s.offset, s.end)) as T
        }
        return when (targetDesc.kind) {
            StructureKind.CLASS, StructureKind.OBJECT -> {
                val s = WireDecoder.readLengthSlice(data, pos, segEnd, 0)
                pos = s.end
                val subDec = MessageSliceDecoder(data, s.offset, s.length, mapDepth + 1, opts, serializersModule)
                deserializer.deserialize(subDec)
            }
            StructureKind.LIST -> {
                if (mapDepth + 1 > opts.maxNestingDepth) {
                    throw OmniBufException("omnibuf: nested WireArray in WireMap exceeds MaxNestingDepth")
                }
                val s = WireDecoder.readLengthSlice(data, pos, segEnd, 2)
                pos = s.end
                val subDec = ListSegmentsDecoder(
                    data, listOf(s), targetDesc.getElementDescriptor(0), WireKind.DEFAULT,
                    mapDepth + 1, opts, serializersModule,
                )
                deserializer.deserialize(subDec)
            }
            StructureKind.MAP -> {
                if (mapDepth + 1 > opts.maxNestingDepth) {
                    throw OmniBufException("omnibuf: nested WireMap in WireMap exceeds MaxNestingDepth")
                }
                val s = WireDecoder.readLengthSlice(data, pos, segEnd, 3)
                pos = s.end
                val subDec = MapSegmentsDecoder(
                    data, listOf(s), targetDesc.getElementDescriptor(0), targetDesc.getElementDescriptor(1),
                    WireKind.DEFAULT, mapDepth + 1, opts, serializersModule,
                )
                deserializer.deserialize(subDec)
            }
            else -> deserializer.deserialize(this)
        }
    }
}
