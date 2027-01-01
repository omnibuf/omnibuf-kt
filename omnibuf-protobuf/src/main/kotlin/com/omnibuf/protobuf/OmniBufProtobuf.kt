package com.omnibuf.protobuf

import com.google.protobuf.ByteString
import com.google.protobuf.DescriptorProtos.Edition
import com.google.protobuf.DescriptorProtos.FeatureSet
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto
import com.google.protobuf.DescriptorProtos.FileDescriptorProto
import com.google.protobuf.Descriptors.Descriptor
import com.google.protobuf.Descriptors.EnumValueDescriptor
import com.google.protobuf.Descriptors.FieldDescriptor
import com.google.protobuf.Descriptors.FileDescriptor
import com.google.protobuf.DynamicMessage
import com.google.protobuf.Message
import com.google.protobuf.MessageOrBuilder
import com.omnibuf.MarshalOptions
import com.omnibuf.OmniBufException
import com.omnibuf.PrefixVarint
import com.omnibuf.SchemaMeta
import com.omnibuf.UnmarshalOptions
import com.omnibuf.WireDecoder
import com.omnibuf.WireEncoder
import com.omnibuf.WireType
import java.util.concurrent.ConcurrentHashMap

/**
 * Descriptor-driven OmniBuf v1 codec for standard Protobuf JVM/Kotlin messages
 * (`GeneratedMessage`, `protobuf-kotlin` DSL types, and `DynamicMessage`), implementing
 * `TIER_PROTOBUF_TYPES` with full Protobuf Editions 2023/2024/2026 support.
 */
public object OmniBufProtobuf {
    private const val EDITION_PROTO2_VALUE: Int = 998
    private const val EDITION_PROTO3_VALUE: Int = 999
    private const val EDITION_2023_VALUE: Int = 1000
    private const val EDITION_2024_VALUE: Int = 1001
    private const val EDITION_2026_VALUE: Int = 1002

    private val EMPTY_BYTES = ByteArray(0)

    private class DescriptorPlan(
        val descriptor: Descriptor,
        val isEditions: Boolean,
        val isExtendable: Boolean,
        val orderedFields: Array<FieldDescriptor>,
    )

    private val planCache = ConcurrentHashMap<Descriptor, DescriptorPlan>()

    public fun marshal(
        message: MessageOrBuilder,
        options: MarshalOptions = MarshalOptions.DEFAULT,
    ): ByteArray {
        val plan = validatedPlanFor(message)
        if (!message.isInitialized) {
            throw OmniBufException("omnibuf: protobuf message has uninitialized required fields")
        }
        val enc = WireEncoder()
        if (options.selfDescribing) {
            val cyclicOut = BooleanArray(1)
            var meta = buildSchemaMeta(plan.descriptor, 1, HashSet(), cyclicOut)
            if (cyclicOut[0]) {
                meta = buildValueSchemaMeta(message, 1)
            }
            meta?.writeField0(enc, options.deterministic)
        }
        encodeMessage(enc, message, plan, options.deterministic)
        return enc.toByteArray()
    }

    public fun unmarshal(
        data: ByteArray,
        builder: Message.Builder,
        options: UnmarshalOptions = UnmarshalOptions.DEFAULT,
    ) {
        val plan = validatedPlanFor(builder)
        builder.clear()
        val dec = WireDecoder(data, 0, data.size, options)
        decodeIntoBuilder(dec, builder, plan, 0)
        if (!builder.isInitialized) {
            throw OmniBufException(
                "omnibuf: protobuf message missing required fields: ${builder.findInitializationErrors()}"
            )
        }
    }

    @Suppress("UNCHECKED_CAST")
    public fun <M : Message> unmarshal(
        data: ByteArray,
        defaultInstance: M,
        options: UnmarshalOptions = UnmarshalOptions.DEFAULT,
    ): M {
        val builder = defaultInstance.newBuilderForType()
        unmarshal(data, builder, options)
        return builder.build() as M
    }

    public fun schemaMetaFor(descriptor: Descriptor): SchemaMeta? {
        validateDescriptorSupported(descriptor)
        return buildSchemaMeta(descriptor, 1, HashSet(), BooleanArray(1))
    }

    private fun isEditionsFile(file: FileDescriptor?): Boolean =
        file != null && file.toProto().syntax == "editions"

    private fun isMessageLike(fd: FieldDescriptor): Boolean =
        fd.type == FieldDescriptor.Type.MESSAGE ||
            (fd.type == FieldDescriptor.Type.GROUP && isEditionsFile(fd.file))

    private fun extractEditionNumber(proto: FileDescriptorProto): Int {
        if (proto.hasEdition()) {
            return proto.edition.number
        }
        val unknown = proto.unknownFields
        if (unknown.hasField(FileDescriptorProto.EDITION_FIELD_NUMBER)) {
            val varints = unknown.getField(FileDescriptorProto.EDITION_FIELD_NUMBER).varintList
            if (varints.isNotEmpty()) return varints[0].toInt()
        }
        return Edition.EDITION_UNKNOWN_VALUE
    }

    private fun hasEditionField(proto: FileDescriptorProto): Boolean =
        proto.hasEdition() || proto.unknownFields.hasField(FileDescriptorProto.EDITION_FIELD_NUMBER)

    private fun isDescriptorOptionExtension(ext: FieldDescriptorProto): Boolean {
        var extendee = ext.extendee
        if (extendee.isNullOrEmpty()) return false
        if (!extendee.startsWith(".")) extendee = ".$extendee"
        if (!extendee.startsWith(".google.protobuf.") || !extendee.endsWith("Options")) return false
        return extendee.indexOf('.', ".google.protobuf.".length) < 0
    }

    private fun defaultEditionFeatures(): FeatureSet =
        FeatureSet.newBuilder()
            .setFieldPresence(FeatureSet.FieldPresence.EXPLICIT)
            .setEnumType(FeatureSet.EnumType.OPEN)
            .setRepeatedFieldEncoding(FeatureSet.RepeatedFieldEncoding.PACKED)
            .setUtf8Validation(FeatureSet.Utf8Validation.VERIFY)
            .setMessageEncoding(FeatureSet.MessageEncoding.LENGTH_PREFIXED)
            .setJsonFormat(FeatureSet.JsonFormat.ALLOW)
            .build()

    private fun resolveMessageFeatures(md: Descriptor): FeatureSet {
        val chain = ArrayDeque<Descriptor>()
        var cur: Descriptor? = md
        while (cur != null) {
            chain.addFirst(cur)
            cur = cur.containingType
        }
        val fb = defaultEditionFeatures().toBuilder()
        fb.mergeFrom(md.file.toProto().options.features)
        for (d in chain) {
            fb.mergeFrom(d.toProto().options.features)
        }
        return fb.build()
    }

    private fun resolveFieldFeatures(fd: FieldDescriptor, messageFeatures: FeatureSet): FeatureSet {
        val fb = messageFeatures.toBuilder()
        fd.containingOneof?.let { fb.mergeFrom(it.toProto().options.features) }
        fb.mergeFrom(fd.toProto().options.features)
        return fb.build()
    }

    private fun validateFileSupported(file: FileDescriptor) {
        val proto = file.toProto()
        if (proto.syntax == "editions") {
            val edition = extractEditionNumber(proto)
            if (edition != EDITION_2023_VALUE && edition != EDITION_2024_VALUE && edition != EDITION_2026_VALUE) {
                throw OmniBufException("omnibuf: unsupported protobuf edition $edition in ${file.name}")
            }
            for (ext in proto.extensionList) {
                if (!isDescriptorOptionExtension(ext)) {
                    throw OmniBufException(
                        "omnibuf: editions extensions are not supported in ${file.name} (${ext.name} extends ${ext.extendee})"
                    )
                }
            }
            return
        }
        val syntax = proto.syntax
        if (syntax.isNotEmpty() && syntax != "proto2" && syntax != "proto3") {
            throw OmniBufException("omnibuf: unsupported protobuf edition/syntax \"$syntax\" in ${file.name}")
        }
        if (hasEditionField(proto)) {
            val edition = extractEditionNumber(proto)
            if (edition != EDITION_PROTO2_VALUE && edition != EDITION_PROTO3_VALUE) {
                throw OmniBufException("omnibuf: unsupported protobuf edition $edition in ${file.name}")
            }
        }
    }

    private fun validateDescriptorSupported(root: Descriptor) {
        validateDescriptorRecursive(root, HashSet(), HashSet())
    }

    private fun validateDescriptorRecursive(
        md: Descriptor,
        visited: MutableSet<Descriptor>,
        validatedFiles: MutableSet<FileDescriptor>,
    ) {
        if (!visited.add(md)) return
        val file = md.file
        if (validatedFiles.add(file)) validateFileSupported(file)
        val isEditions = isEditionsFile(file)
        var mdFeatures: FeatureSet? = null
        if (isEditions) {
            if (md.isExtendable) {
                throw OmniBufException("omnibuf: editions extension ranges are not supported on message ${md.fullName}")
            }
            for (ext in md.toProto().extensionList) {
                if (!isDescriptorOptionExtension(ext)) {
                    throw OmniBufException(
                        "omnibuf: editions extensions are not supported on message ${md.fullName} (${ext.name} extends ${ext.extendee})"
                    )
                }
            }
            mdFeatures = resolveMessageFeatures(md)
        }

        for (fd in md.fields) {
            if (fd.type == FieldDescriptor.Type.GROUP && !isEditions) {
                throw OmniBufException("omnibuf: proto2 groups are not supported: ${fd.fullName}")
            }
            if (fd.isMapField) {
                val entryDesc = fd.messageType
                val keyFd = entryDesc.findFieldByNumber(1)
                val valFd = entryDesc.findFieldByNumber(2)
                if (isEditions) {
                    val mapBase = mdFeatures!!.toBuilder()
                        .mergeFrom(fd.toProto().options.features)
                        .mergeFrom(entryDesc.toProto().options.features)
                        .build()
                    if (keyFd != null) {
                        val kf = mapBase.toBuilder().mergeFrom(keyFd.toProto().options.features).build()
                        if (keyFd.type == FieldDescriptor.Type.STRING && kf.utf8Validation != FeatureSet.Utf8Validation.VERIFY) {
                            throw OmniBufException("omnibuf: editions UTF-8 NONE is not supported (${fd.fullName}.key)")
                        }
                    }
                    if (valFd != null) {
                        val vf = mapBase.toBuilder().mergeFrom(valFd.toProto().options.features).build()
                        if (valFd.type == FieldDescriptor.Type.STRING && vf.utf8Validation != FeatureSet.Utf8Validation.VERIFY) {
                            throw OmniBufException("omnibuf: editions UTF-8 NONE is not supported (${fd.fullName}.value)")
                        }
                    }
                }
                if (valFd != null) {
                    if (valFd.type == FieldDescriptor.Type.GROUP && !isEditionsFile(valFd.file)) {
                        throw OmniBufException("omnibuf: proto2 groups are not supported: ${valFd.fullName}")
                    }
                    if (isMessageLike(valFd)) {
                        validateDescriptorRecursive(valFd.messageType, visited, validatedFiles)
                    }
                }
                continue
            }

            if (isEditions) {
                val fdFeatures = resolveFieldFeatures(fd, mdFeatures!!)
                if (fd.isRequired ||
                    (fdFeatures.fieldPresence != FeatureSet.FieldPresence.EXPLICIT &&
                        fdFeatures.fieldPresence != FeatureSet.FieldPresence.IMPLICIT)
                ) {
                    throw OmniBufException("omnibuf: editions LEGACY_REQUIRED is not supported (${fd.fullName})")
                }
                if (fd.type == FieldDescriptor.Type.STRING && fdFeatures.utf8Validation != FeatureSet.Utf8Validation.VERIFY) {
                    throw OmniBufException("omnibuf: editions UTF-8 NONE is not supported (${fd.fullName})")
                }
            }

            if (isMessageLike(fd)) {
                validateDescriptorRecursive(fd.messageType, visited, validatedFiles)
            }
        }
    }

    private fun validatedPlanFor(message: MessageOrBuilder): DescriptorPlan {
        val md = message.descriptorForType
        if (message !is DynamicMessage && message !is DynamicMessage.Builder) {
            planCache[md]?.let { return it }
            validateDescriptorSupported(md)
            val plan = buildDescriptorPlan(md)
            planCache.putIfAbsent(md, plan)
            return plan
        }
        validateDescriptorSupported(md)
        return buildDescriptorPlan(md)
    }

    private fun planForNested(message: MessageOrBuilder): DescriptorPlan {
        val md = message.descriptorForType
        if (message !is DynamicMessage && message !is DynamicMessage.Builder) {
            planCache[md]?.let { return it }
            validateDescriptorSupported(md)
            val plan = buildDescriptorPlan(md)
            planCache.putIfAbsent(md, plan)
            return plan
        }
        return buildDescriptorPlan(md)
    }

    private fun buildDescriptorPlan(md: Descriptor): DescriptorPlan {
        val isEditions = isEditionsFile(md.file)
        val ordered = orderedFields(md, isEditions)
        return DescriptorPlan(md, isEditions, md.isExtendable, ordered.toTypedArray())
    }

    private fun orderedFields(md: Descriptor, isEditions: Boolean = isEditionsFile(md.file)): List<FieldDescriptor> {
        val fds = md.fields
        var ascending = true
        for (i in fds.indices) {
            val fd = fds[i]
            if (fd.type == FieldDescriptor.Type.GROUP && !isEditions) {
                throw OmniBufException("omnibuf: proto2 groups are not supported: ${fd.fullName}")
            }
            if (i > 0 && fd.number < fds[i - 1].number) ascending = false
        }
        return if (ascending) fds else fds.sortedBy { it.number }
    }

    private fun buildSchemaMeta(
        md: Descriptor,
        schemaDepth: Int,
        activeFullNames: MutableSet<String>,
        cyclicOut: BooleanArray,
    ): SchemaMeta? {
        if (!activeFullNames.add(md.fullName)) {
            cyclicOut[0] = true
            return null
        }
        if (schemaDepth + 1 > WireDecoder.MAX_CONTAINER_DEPTH) {
            activeFullNames.remove(md.fullName)
            return null
        }
        try {
            val fds = orderedFields(md)
            val fields = LinkedHashMap<Int, String>(fds.size)
            var children: LinkedHashMap<Int, SchemaMeta>? = null
            for (fd in fds) {
                val fnum = fd.number
                fields[fnum] = fd.name
                val childDesc: Descriptor? = if (fd.isMapField) {
                    val valFd = fd.messageType.findFieldByNumber(2)
                    if (valFd != null && isMessageLike(valFd)) valFd.messageType else null
                } else if (isMessageLike(fd)) {
                    fd.messageType
                } else {
                    null
                }
                if (childDesc != null) {
                    val childMeta = buildSchemaMeta(childDesc, schemaDepth + 2, activeFullNames, cyclicOut)
                    if (childMeta != null && schemaDepth + 3 <= WireDecoder.MAX_CONTAINER_DEPTH) {
                        if (children == null) children = LinkedHashMap()
                        children[fnum] = childMeta
                    }
                }
            }
            return SchemaMeta(md.name, fields, children ?: emptyMap())
        } finally {
            activeFullNames.remove(md.fullName)
        }
    }

    private fun buildValueSchemaMeta(msg: MessageOrBuilder, schemaDepth: Int): SchemaMeta? {
        if (schemaDepth + 1 > WireDecoder.MAX_CONTAINER_DEPTH) return null
        val md = msg.descriptorForType
        val fds = orderedFields(md)
        val fields = LinkedHashMap<Int, String>(fds.size)
        var children: LinkedHashMap<Int, SchemaMeta>? = null
        for (fd in fds) {
            val fnum = fd.number
            fields[fnum] = fd.name
            if (schemaDepth + 3 > WireDecoder.MAX_CONTAINER_DEPTH) continue
            var childMeta: SchemaMeta? = null
            if (fd.isMapField) {
                val valFd = fd.messageType.findFieldByNumber(2)
                if (valFd != null && isMessageLike(valFd)) {
                    val entries = msg.getField(fd) as? List<*>
                    if (entries != null) {
                        for (e in entries) {
                            val sub = (e as? Message)?.getField(valFd) as? MessageOrBuilder
                            if (sub != null) {
                                childMeta = SchemaMeta.merge(childMeta, buildValueSchemaMeta(sub, schemaDepth + 2))
                            }
                        }
                    }
                }
            } else if (isMessageLike(fd)) {
                if (fd.isRepeated) {
                    val list = msg.getField(fd) as? List<*>
                    if (list != null) {
                        for (elem in list) {
                            val sub = elem as? MessageOrBuilder
                            if (sub != null) {
                                childMeta = SchemaMeta.merge(childMeta, buildValueSchemaMeta(sub, schemaDepth + 2))
                            }
                        }
                    }
                } else if (msg.hasField(fd)) {
                    val sub = msg.getField(fd) as? MessageOrBuilder
                    if (sub != null) childMeta = buildValueSchemaMeta(sub, schemaDepth + 2)
                }
            }
            if (childMeta != null) {
                if (children == null) children = LinkedHashMap()
                children[fnum] = childMeta
            }
        }
        return SchemaMeta(md.name, fields, children ?: emptyMap())
    }

    // ========================================================================
    // Encoding
    // ========================================================================

    private fun encodeMessage(
        enc: WireEncoder,
        msg: MessageOrBuilder,
        plan: DescriptorPlan,
        deterministic: Boolean,
    ) {
        if (plan.isExtendable) {
            for (populated in msg.allFields.keys) {
                if (populated.isExtension) {
                    throw OmniBufException("omnibuf: protobuf extensions are not supported: ${populated.fullName}")
                }
            }
        }
        for (fd in plan.orderedFields) {
            if (fd.hasPresence() && !msg.hasField(fd)) continue
            val fnum = fd.number
            val value = msg.getField(fd)

            if (fd.isMapField) {
                val rawEntries = value as List<*>
                if (rawEntries.isEmpty()) continue
                val entryDesc = fd.messageType
                val keyFd = entryDesc.findFieldByNumber(1)
                val valFd = entryDesc.findFieldByNumber(2)
                val keyWT = scalarWireType(keyFd.type)
                val valWT = if (isMessageLike(valFd)) WireType.WIRE_SUB_MSG else scalarWireType(valFd.type)

                val deduped = LinkedHashMap<Any, Any>(rawEntries.size)
                for (rawEntry in rawEntries) {
                    val em = rawEntry as Message
                    deduped[em.getField(keyFd)] = em.getField(valFd)
                }
                val mapToken = enc.beginTypedMapFast(fnum, keyWT, valWT, deduped.size)
                for (entry in WireEncoder.sortMapEntries(deduped, keyWT, deterministic)) {
                    writeProtoElement(enc, keyFd, entry.key, deterministic)
                    writeProtoElement(enc, valFd, entry.value, deterministic)
                }
                enc.endContainerAt(mapToken)
                continue
            }

            if (fd.isRepeated) {
                val list = value as List<*>
                val count = list.size
                if (count == 0) continue
                if (isMessageLike(fd)) {
                    val largeArr = (list[0] as? Message)?.serializedSize?.let { it > 16_383 } == true
                    val arrToken = enc.beginTypedArrayFast(fnum, WireType.WIRE_SUB_MSG, count, largeArr)
                    for (rawElem in list) {
                        val largeElem = (rawElem as? Message)?.serializedSize?.let { it > 16_383 } == true
                        val elemToken = enc.beginInlineSubMsgFast(largeElem)
                        if (rawElem is MessageOrBuilder) {
                            encodeMessage(enc, rawElem, planForNested(rawElem), deterministic)
                        }
                        enc.endContainerAt(elemToken)
                    }
                    enc.endContainerAt(arrToken)
                } else {
                    val elemWT = scalarWireType(fd.type)
                    val arrToken = enc.beginTypedArrayFast(fnum, elemWT, count)
                    for (rawElem in list) {
                        writeProtoElement(enc, fd, rawElem, deterministic)
                    }
                    enc.endContainerAt(arrToken)
                }
                continue
            }

            // Implicit-presence omission check (preserving -0.0 via raw bits)
            if (!fd.hasPresence() && isImplicitZero(fd, value)) continue

            writeSingularField(enc, fd, value, deterministic)
        }
    }

    private fun isImplicitZero(fd: FieldDescriptor, value: Any?): Boolean =
        when (fd.type) {
            FieldDescriptor.Type.UINT32, FieldDescriptor.Type.INT32, FieldDescriptor.Type.SINT32,
            FieldDescriptor.Type.FIXED32, FieldDescriptor.Type.SFIXED32 -> (value as Number).toInt() == 0
            FieldDescriptor.Type.UINT64, FieldDescriptor.Type.INT64, FieldDescriptor.Type.SINT64,
            FieldDescriptor.Type.FIXED64, FieldDescriptor.Type.SFIXED64 -> (value as Number).toLong() == 0L
            FieldDescriptor.Type.ENUM -> (value as EnumValueDescriptor).number == 0
            FieldDescriptor.Type.BOOL -> value != true
            FieldDescriptor.Type.FLOAT -> (value as Number).toFloat().toRawBits() == 0
            FieldDescriptor.Type.DOUBLE -> (value as Number).toDouble().toRawBits() == 0L
            FieldDescriptor.Type.STRING -> (value as? String).isNullOrEmpty()
            FieldDescriptor.Type.BYTES -> (value as? ByteString)?.isEmpty != false
            else -> false
        }

    private fun writeSingularField(
        enc: WireEncoder,
        fd: FieldDescriptor,
        value: Any?,
        deterministic: Boolean,
    ) {
        val fnum = fd.number
        when (fd.type) {
            FieldDescriptor.Type.UINT32 -> enc.writeUint32(fnum, (value as Number).toInt())
            FieldDescriptor.Type.UINT64 -> enc.writeUint(fnum, (value as Number).toLong())
            FieldDescriptor.Type.INT32, FieldDescriptor.Type.SINT32 -> enc.writeSint32(fnum, (value as Number).toInt())
            FieldDescriptor.Type.INT64, FieldDescriptor.Type.SINT64 -> enc.writeSint(fnum, (value as Number).toLong())
            FieldDescriptor.Type.ENUM -> enc.writeSint32(fnum, (value as EnumValueDescriptor).number)
            FieldDescriptor.Type.BOOL -> enc.writeBool(fnum, value == true)
            FieldDescriptor.Type.FIXED32 -> enc.writeFixed32(fnum, (value as Number).toInt())
            FieldDescriptor.Type.SFIXED32 -> enc.writeSfixed32(fnum, (value as Number).toInt())
            FieldDescriptor.Type.FLOAT -> enc.writeFloat32(fnum, (value as Number).toFloat())
            FieldDescriptor.Type.FIXED64 -> enc.writeFixed64(fnum, (value as Number).toLong())
            FieldDescriptor.Type.SFIXED64 -> enc.writeSfixed64(fnum, (value as Number).toLong())
            FieldDescriptor.Type.DOUBLE -> enc.writeFloat64(fnum, (value as Number).toDouble())
            FieldDescriptor.Type.STRING -> enc.writeString(fnum, value?.toString() ?: "")
            FieldDescriptor.Type.BYTES -> enc.writeBytes(fnum, (value as? ByteString)?.toByteArray() ?: EMPTY_BYTES)
            FieldDescriptor.Type.MESSAGE, FieldDescriptor.Type.GROUP -> {
                if (fd.type == FieldDescriptor.Type.GROUP && !isEditionsFile(fd.file)) {
                    throw OmniBufException("omnibuf: proto2 groups are not supported: ${fd.fullName}")
                }
                if (value is MessageOrBuilder) {
                    val largeSub = (value as? Message)?.serializedSize?.let { it > 16_383 } == true
                    val subToken = enc.beginSubMsgFast(fnum, largeSub)
                    encodeMessage(enc, value, planForNested(value), deterministic)
                    enc.endContainerAt(subToken)
                }
            }
            else -> throw OmniBufException("omnibuf: unsupported protobuf type: ${fd.type}")
        }
    }

    private fun writeProtoElement(
        enc: WireEncoder,
        fd: FieldDescriptor,
        value: Any?,
        deterministic: Boolean,
    ) {
        when (fd.type) {
            FieldDescriptor.Type.UINT32 -> enc.writeVarint((value as Number).toInt().toLong() and 0xFFFF_FFFFL)
            FieldDescriptor.Type.UINT64 -> enc.writeVarint((value as Number).toLong())
            FieldDescriptor.Type.INT32, FieldDescriptor.Type.SINT32 -> enc.writeVarint(PrefixVarint.encodeZigZag32((value as Number).toInt()))
            FieldDescriptor.Type.INT64, FieldDescriptor.Type.SINT64 -> enc.writeVarint(PrefixVarint.encodeZigZag64((value as Number).toLong()))
            FieldDescriptor.Type.ENUM -> enc.writeVarint(PrefixVarint.encodeZigZag32((value as EnumValueDescriptor).number))
            FieldDescriptor.Type.BOOL -> enc.writeRawByte(if (value == true) 1 else 0)
            FieldDescriptor.Type.FIXED32, FieldDescriptor.Type.SFIXED32 -> enc.writeInlineFixed32((value as Number).toInt())
            FieldDescriptor.Type.FLOAT -> enc.writeInlineFixed32((value as Number).toFloat().toRawBits())
            FieldDescriptor.Type.FIXED64, FieldDescriptor.Type.SFIXED64 -> enc.writeInlineFixed64((value as Number).toLong())
            FieldDescriptor.Type.DOUBLE -> enc.writeInlineFixed64((value as Number).toDouble().toRawBits())
            FieldDescriptor.Type.STRING -> enc.writeStringElement(value?.toString() ?: "")
            FieldDescriptor.Type.BYTES -> enc.writeBytesElement((value as? ByteString)?.toByteArray() ?: EMPTY_BYTES)
            FieldDescriptor.Type.MESSAGE, FieldDescriptor.Type.GROUP -> {
                if (fd.type == FieldDescriptor.Type.GROUP && !isEditionsFile(fd.file)) {
                    throw OmniBufException("omnibuf: proto2 groups are not supported: ${fd.fullName}")
                }
                val elemToken = enc.beginInlineSubMsgFast()
                if (value is MessageOrBuilder) {
                    encodeMessage(enc, value, planForNested(value), deterministic)
                }
                enc.endContainerAt(elemToken)
            }
            else -> throw OmniBufException("omnibuf: unsupported protobuf element type: ${fd.type}")
        }
    }

    // ========================================================================
    // Decoding
    // ========================================================================

    private fun decodeIntoBuilder(
        dec: WireDecoder,
        builder: Message.Builder,
        plan: DescriptorPlan,
        depth: Int,
    ) {
        if (depth > dec.maxNestingDepth) {
            throw OmniBufException("omnibuf: nesting depth exceeds MaxNestingDepth")
        }
        val md = plan.descriptor
        val isEditions = plan.isEditions
        var mapAccumulators: HashMap<FieldDescriptor, LinkedHashMap<Any, Any>>? = null

        while (dec.hasRemaining()) {
            val tag = dec.readTag()
            val fnum = (tag ushr 4).toInt()
            val wt = (tag and 0x0FL).toInt()
            if (fnum == 0) {
                dec.skipOrValidateUnknown(0, wt, depth)
                continue
            }
            val fd = md.findFieldByNumber(fnum)
            if (fd == null) {
                dec.skipOrValidateUnknown(fnum, wt, depth)
                continue
            }
            if (fd.type == FieldDescriptor.Type.GROUP && !isEditions) {
                throw OmniBufException("omnibuf: proto2 groups are not supported: ${fd.fullName}")
            }

            if (fd.isMapField) {
                if (wt != WireType.WIRE_MAP) {
                    dec.skipOrValidateUnknown(fnum, wt, depth)
                    continue
                }
                val entryDesc = fd.messageType
                val keyFd = entryDesc.findFieldByNumber(1)
                val valFd = entryDesc.findFieldByNumber(2)
                val expectedKeyWT = scalarWireType(keyFd.type)
                val expectedValWT = if (isMessageLike(valFd)) WireType.WIRE_SUB_MSG else scalarWireType(valFd.type)

                val mapState = dec.beginMap(expectedKeyWT, expectedValWT, depth)
                if (mapState < 0L) continue
                val count = mapState.toInt()
                val mapLimit = (mapState ushr 32).toInt()

                if (mapAccumulators == null) mapAccumulators = HashMap()
                val acc = mapAccumulators.getOrPut(fd) {
                    val m = LinkedHashMap<Any, Any>()
                    val existing = builder.getField(fd) as List<*>
                    for (rawEm in existing) {
                        val em = rawEm as Message
                        m[em.getField(keyFd)] = em.getField(valFd)
                    }
                    m
                }
                val sampleEntryBuilder = if (isMessageLike(valFd)) builder.newBuilderForField(fd) else null
                for (i in 0 until count) {
                    val k = readProtoElement(dec, keyFd, null, depth + 1)!!
                    val v = readProtoElement(dec, valFd, sampleEntryBuilder, depth + 1)
                    if (v != null) {
                        if (!acc.containsKey(k) && acc.size >= dec.maxCollectionElements) {
                            throw OmniBufException("omnibuf: accumulated WireMap count exceeds maxCollectionElements")
                        }
                        acc[k] = v
                    } else if (valFd.type == FieldDescriptor.Type.ENUM && valFd.legacyEnumFieldTreatedAsClosed()) {
                        acc.remove(k)
                    }
                }
                dec.endContainer(mapLimit)
                continue
            }

            if (fd.isRepeated) {
                if (wt != WireType.WIRE_ARRAY) {
                    dec.skipOrValidateUnknown(fnum, wt, depth)
                    continue
                }
                val expectedElemWT = if (isMessageLike(fd)) WireType.WIRE_SUB_MSG else scalarWireType(fd.type)
                val arrState = dec.beginArray(expectedElemWT, depth)
                if (arrState < 0L) continue
                val count = arrState.toInt()
                val arrLimit = (arrState ushr 32).toInt()
                if (builder.getRepeatedFieldCount(fd).toLong() + count.toLong() > dec.maxCollectionElements.toLong()) {
                    throw OmniBufException("omnibuf: accumulated WireArray count exceeds maxCollectionElements")
                }
                for (i in 0 until count) {
                    val elem = readProtoElement(dec, fd, builder, depth + 1)
                    if (elem != null) builder.addRepeatedField(fd, elem)
                }
                dec.endContainer(arrLimit)
                continue
            }

            if (fd.type == FieldDescriptor.Type.BOOL) {
                if (wt != WireType.WIRE_BOOL_FALSE && wt != WireType.WIRE_BOOL_TRUE) {
                    dec.skipOrValidateUnknown(fnum, wt, depth)
                    continue
                }
                builder.setField(fd, wt == WireType.WIRE_BOOL_TRUE)
                continue
            }

            if (isMessageLike(fd)) {
                if (wt != WireType.WIRE_SUB_MSG) {
                    dec.skipOrValidateUnknown(fnum, wt, depth)
                    continue
                }
                val subLimit = dec.readLengthPrefixedLimit(0)
                val subBuilder = if (builder.hasField(fd)) {
                    (builder.getField(fd) as Message).toBuilder()
                } else {
                    builder.newBuilderForField(fd)
                }
                decodeIntoBuilder(dec, subBuilder, planForNested(subBuilder), depth + 1)
                dec.endContainer(subLimit)
                builder.setField(fd, subBuilder.buildPartial())
                continue
            }

            val expectedWT = scalarWireType(fd.type)
            if (wt != expectedWT) {
                dec.skipOrValidateUnknown(fnum, wt, depth)
                continue
            }
            val value = readSingularScalar(dec, fd)
            if (value != null) {
                builder.setField(fd, value)
            } else if (fd.type == FieldDescriptor.Type.ENUM && fd.legacyEnumFieldTreatedAsClosed()) {
                val realOneof = fd.realContainingOneof
                if (realOneof != null) builder.clearOneof(realOneof) else builder.clearField(fd)
            }
        }

        if (mapAccumulators != null) {
            for ((fd, acc) in mapAccumulators) {
                val entryDesc = fd.messageType
                val keyFd = entryDesc.findFieldByNumber(1)
                val valFd = entryDesc.findFieldByNumber(2)
                builder.clearField(fd)
                for ((k, v) in acc) {
                    val eb = builder.newBuilderForField(fd)
                    eb.setField(keyFd, k)
                    eb.setField(valFd, v)
                    builder.addRepeatedField(fd, eb.buildPartial())
                }
            }
        }
    }

    private fun readSingularScalar(dec: WireDecoder, fd: FieldDescriptor): Any? =
        when (fd.type) {
            FieldDescriptor.Type.UINT32 -> dec.readUint32()
            FieldDescriptor.Type.UINT64 -> dec.readUint64()
            FieldDescriptor.Type.INT32, FieldDescriptor.Type.SINT32 -> dec.readSint32()
            FieldDescriptor.Type.INT64, FieldDescriptor.Type.SINT64 -> dec.readSint64()
            FieldDescriptor.Type.ENUM -> {
                val rawNum = dec.readSint32()
                if (fd.legacyEnumFieldTreatedAsClosed()) {
                    fd.enumType.findValueByNumber(rawNum)
                } else {
                    fd.enumType.findValueByNumberCreatingIfUnknown(rawNum)
                }
            }
            FieldDescriptor.Type.FIXED32, FieldDescriptor.Type.SFIXED32 -> dec.readFixed32()
            FieldDescriptor.Type.FLOAT -> dec.readFloat32()
            FieldDescriptor.Type.FIXED64, FieldDescriptor.Type.SFIXED64 -> dec.readFixed64()
            FieldDescriptor.Type.DOUBLE -> dec.readFloat64()
            FieldDescriptor.Type.STRING -> dec.readString()
            FieldDescriptor.Type.BYTES -> ByteString.copyFrom(dec.readBytes())
            else -> throw OmniBufException("omnibuf: unexpected protobuf scalar: ${fd.type}")
        }

    private fun readProtoElement(
        dec: WireDecoder,
        fd: FieldDescriptor,
        parentBuilder: Message.Builder?,
        containerDepth: Int,
    ): Any? =
        when (fd.type) {
            FieldDescriptor.Type.BOOL -> dec.readContainerBool()
            FieldDescriptor.Type.MESSAGE, FieldDescriptor.Type.GROUP -> {
                if (fd.type == FieldDescriptor.Type.GROUP && !isEditionsFile(fd.file)) {
                    throw OmniBufException("omnibuf: proto2 groups are not supported: ${fd.fullName}")
                }
                val elemLimit = dec.readLengthPrefixedLimit(0)
                val subBuilder = parentBuilder?.newBuilderForField(fd) ?: DynamicMessage.newBuilder(fd.messageType)
                decodeIntoBuilder(dec, subBuilder, planForNested(subBuilder), containerDepth + 1)
                dec.endContainer(elemLimit)
                subBuilder.buildPartial()
            }
            else -> readSingularScalar(dec, fd)
        }

    private fun scalarWireType(type: FieldDescriptor.Type): Int =
        when (type) {
            FieldDescriptor.Type.UINT32, FieldDescriptor.Type.UINT64 -> WireType.WIRE_UINT
            FieldDescriptor.Type.INT32, FieldDescriptor.Type.INT64,
            FieldDescriptor.Type.SINT32, FieldDescriptor.Type.SINT64,
            FieldDescriptor.Type.ENUM -> WireType.WIRE_SINT
            FieldDescriptor.Type.BOOL -> WireType.WIRE_BOOL_FALSE
            FieldDescriptor.Type.FIXED32 -> WireType.WIRE_FIXED32
            FieldDescriptor.Type.SFIXED32 -> WireType.WIRE_SFIXED32
            FieldDescriptor.Type.FLOAT -> WireType.WIRE_FLOAT32
            FieldDescriptor.Type.FIXED64 -> WireType.WIRE_FIXED64
            FieldDescriptor.Type.SFIXED64 -> WireType.WIRE_SFIXED64
            FieldDescriptor.Type.DOUBLE -> WireType.WIRE_FLOAT64
            FieldDescriptor.Type.STRING -> WireType.WIRE_STRING
            FieldDescriptor.Type.BYTES -> WireType.WIRE_BYTES
            FieldDescriptor.Type.GROUP -> throw OmniBufException("omnibuf: proto2 groups are not supported")
            else -> throw OmniBufException("omnibuf: unsupported protobuf scalar: $type")
        }
}
