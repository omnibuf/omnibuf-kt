package com.omnibuf.plugin

import com.google.protobuf.DescriptorProtos.DescriptorProto
import com.google.protobuf.DescriptorProtos.EnumDescriptorProto
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto.Label
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto.Type
import com.google.protobuf.DescriptorProtos.FileDescriptorProto
import com.google.protobuf.TextFormat
import com.google.protobuf.compiler.PluginProtos.CodeGeneratorRequest
import com.google.protobuf.compiler.PluginProtos.CodeGeneratorResponse
import com.omnibuf.WireType
import java.io.IOException

/**
 * `protoc-gen-omnibuf-kt` code generator plugin.
 *
 * Reads a [CodeGeneratorRequest] from `System.in` and emits pure Kotlin Multiplatform (`commonMain`)
 * source files per message with `encodeOmniBuf()` / `decodeOmniBuf()`, Field #0 `SchemaMeta`,
 * and lazy `Opaque<Msg>` wrappers supporting typed `get*` / `set*` / `clear*` / `marshal()` splicing.
 */
public object ProtocGenOmniBufKt {
    private const val MAX_FIELD_NUMBER = (1 shl 29) - 1

    private val KOTLIN_RESERVED = setOf(
        "as", "break", "class", "continue", "do", "else", "false", "for", "fun", "if",
        "in", "interface", "is", "null", "object", "package", "return", "super", "this",
        "throw", "true", "try", "typealias", "typeof", "val", "var", "when", "while",
        "buffer", "offset", "length", "dirtyMask", "dirtySet", "EMPTY_BYTES",
    )

    private class PluginValidationException(message: String) : RuntimeException(message)

    private data class OneofInfo(
        val protoIndex: Int,
        val protoName: String,
        val camelName: String,
        val pascalName: String,
        val memberNumbers: MutableList<Int> = ArrayList(),
        val memberWireMasks: MutableList<Int> = ArrayList(),
    )

    private data class MessageInfo(
        val sourceFileName: String,
        val protoFullName: String,
        val simpleName: String,
        val schemaTypeName: String,
        val kotlinPackage: String,
        val isProto2: Boolean,
        val isEditions: Boolean,
        val descriptor: DescriptorProto,
        val mapEntries: Map<String, DescriptorProto>,
    ) {
        val modelClass: String get() = "OmniBuf$simpleName"
        val opaqueClass: String get() = "Opaque$simpleName"
        val qualifiedModel: String get() = if (kotlinPackage.isEmpty()) modelClass else "$kotlinPackage.$modelClass"
        val qualifiedOpaque: String get() = if (kotlinPackage.isEmpty()) opaqueClass else "$kotlinPackage.$opaqueClass"
    }

    private data class FieldDefault(
        val isNonZero: Boolean,
        val ktExpr: String,
        val defaultBytes: ByteArray? = null,
    ) {
        companion object {
            val ZERO_OBJECT = FieldDefault(false, "null", null)
        }
    }

    private data class ResolvedField(
        val proto: FieldDescriptorProto,
        val number: Int,
        val protoName: String,
        val camelName: String,
        val pascalName: String,
        val isMap: Boolean,
        val isRepeated: Boolean,
        val hasExplicitScalarPresence: Boolean,
        val oneof: OneofInfo?,
        val mapKeyProto: FieldDescriptorProto?,
        val mapValProto: FieldDescriptorProto?,
        val subMessage: MessageInfo?,
        val defaultValue: FieldDefault,
    )

    private data class ResolvedMessage(
        val info: MessageInfo,
        val fields: MutableList<ResolvedField> = ArrayList(),
        val oneofs: MutableList<OneofInfo> = ArrayList(),
    )

    @JvmStatic
    public fun main(args: Array<String>) {
        val request = CodeGeneratorRequest.parseFrom(System.`in`)
        val response = generate(request)
        response.writeTo(System.out)
        System.out.flush()
    }

    public fun generate(request: CodeGeneratorRequest): CodeGeneratorResponse {
        val resp = CodeGeneratorResponse.newBuilder()
            .setSupportedFeatures(EditionResolver.SUPPORTED_FEATURES)
            .setMinimumEdition(EditionResolver.MIN_EDITION)
            .setMaximumEdition(EditionResolver.MAX_EDITION)

        try {
            val targetFiles = request.fileToGenerateList.toSet()
            val fileIsEditions = HashMap<String, Boolean>()
            val unresolvedDepFiles = HashMap<String, FileDescriptorProto>()
            val processedFiles = ArrayList<FileDescriptorProto>(request.protoFileCount)

            for (file in request.protoFileList) {
                val isEd = EditionResolver.isEditions(file)
                fileIsEditions[file.name] = isEd
                if (targetFiles.contains(file.name)) {
                    processedFiles.add(EditionResolver.resolve(file))
                } else {
                    unresolvedDepFiles[file.name] = file
                    processedFiles.add(file)
                }
            }

            val registry = LinkedHashMap<String, MessageInfo>()
            val enumRegistry = LinkedHashMap<String, EnumDescriptorProto>()
            val usedClassNamesByPkg = HashMap<String, MutableSet<String>>()
            val reservedTopLevelSimple = HashMap<String, String>()

            for (file in processedFiles) {
                val protoPkg = file.`package`
                val ktPkg = resolveKotlinPackage(file)
                val protoPrefix = if (protoPkg.isEmpty()) "." else ".$protoPkg."
                val pkgClasses = usedClassNamesByPkg.getOrPut(ktPkg) { HashSet() }
                for (msg in file.messageTypeList) {
                    if (!msg.options.mapEntry) {
                        val fullProto = protoPrefix + msg.name
                        reservedTopLevelSimple[fullProto] = allocateUniqueSimpleName(msg.name, pkgClasses)
                    }
                }
            }

            for (file in processedFiles) {
                val protoPkg = file.`package`
                val ktPkg = resolveKotlinPackage(file)
                val isEditions = fileIsEditions[file.name] == true
                val isProto2 = !isEditions && file.syntax != "proto3"
                val protoPrefix = if (protoPkg.isEmpty()) "." else ".$protoPkg."
                val pkgClasses = usedClassNamesByPkg.getOrPut(ktPkg) { HashSet() }

                if (targetFiles.contains(file.name)) {
                    validateFileExtensions(file)
                }

                for (ed in file.enumTypeList) {
                    enumRegistry[protoPrefix + ed.name] = ed
                }

                for (msg in file.messageTypeList) {
                    val fullProto = protoPrefix + msg.name
                    val topSimple = reservedTopLevelSimple[fullProto] ?: msg.name
                    registerMessageRecursive(
                        sourceFileName = file.name,
                        isTargetFile = targetFiles.contains(file.name),
                        kotlinPackage = ktPkg,
                        isProto2 = isProto2,
                        isEditions = isEditions,
                        fullProtoName = fullProto,
                        simpleName = topSimple,
                        isTopLevel = true,
                        msg = msg,
                        pkgClasses = pkgClasses,
                        registry = registry,
                        enumRegistry = enumRegistry,
                    )
                }
            }

            val resolvedCache = LinkedHashMap<String, ResolvedMessage>()
            val validatedDepFiles = HashSet<String>()
            val targetMessages = registry.values.filter { targetFiles.contains(it.sourceFileName) }
            for (info in targetMessages) {
                resolveMessageGraph(info, registry, enumRegistry, unresolvedDepFiles, validatedDepFiles, resolvedCache)
            }

            for (info in targetMessages) {
                val resolved = resolvedCache[info.protoFullName]!!
                val dirPrefix = if (info.kotlinPackage.isEmpty()) "" else info.kotlinPackage.replace('.', '/') + "/"
                resp.addFile(
                    CodeGeneratorResponse.File.newBuilder()
                        .setName("$dirPrefix${info.modelClass}.kt")
                        .setContent(emitMessageFile(info.sourceFileName, resolved, resolvedCache))
                        .build()
                )
            }

            return resp.build()
        } catch (e: PluginValidationException) {
            return CodeGeneratorResponse.newBuilder()
                .setSupportedFeatures(EditionResolver.SUPPORTED_FEATURES)
                .setMinimumEdition(EditionResolver.MIN_EDITION)
                .setMaximumEdition(EditionResolver.MAX_EDITION)
                .setError(e.message ?: "plugin validation error")
                .build()
        } catch (e: IllegalArgumentException) {
            return CodeGeneratorResponse.newBuilder()
                .setSupportedFeatures(EditionResolver.SUPPORTED_FEATURES)
                .setMinimumEdition(EditionResolver.MIN_EDITION)
                .setMaximumEdition(EditionResolver.MAX_EDITION)
                .setError(e.message ?: "invalid argument")
                .build()
        }
    }

    private fun resolveKotlinPackage(file: FileDescriptorProto): String =
        if (file.options.hasJavaPackage() && file.options.javaPackage.isNotEmpty()) {
            file.options.javaPackage
        } else {
            file.`package`
        }

    private fun allocateUniqueSimpleName(base: String, used: MutableSet<String>): String {
        if (used.add(base)) return base
        var idx = 2
        while (true) {
            val cand = "${base}_$idx"
            if (used.add(cand)) return cand
            idx++
        }
    }

    private fun validateFileExtensions(file: FileDescriptorProto) {
        for (ext in file.extensionList) {
            if (!EditionResolver.isDescriptorOptionExtension(ext)) {
                throw PluginValidationException(
                    "omnibuf: extensions are not supported in ${file.name} (${ext.name} extends ${ext.extendee})"
                )
            }
        }
    }

    private fun validateMessageExtensions(fullProtoName: String, msg: DescriptorProto) {
        if (msg.extensionRangeCount > 0) {
            throw PluginValidationException("omnibuf: extension ranges are not supported on message $fullProtoName")
        }
        for (ext in msg.extensionList) {
            if (!EditionResolver.isDescriptorOptionExtension(ext)) {
                throw PluginValidationException(
                    "omnibuf: extensions are not supported on message $fullProtoName (${ext.name} extends ${ext.extendee})"
                )
            }
        }
    }

    private fun registerMessageRecursive(
        sourceFileName: String,
        isTargetFile: Boolean,
        kotlinPackage: String,
        isProto2: Boolean,
        isEditions: Boolean,
        fullProtoName: String,
        simpleName: String,
        isTopLevel: Boolean,
        msg: DescriptorProto,
        pkgClasses: MutableSet<String>,
        registry: MutableMap<String, MessageInfo>,
        enumRegistry: MutableMap<String, EnumDescriptorProto>,
    ) {
        if (msg.options.mapEntry) return
        if (isTargetFile) validateMessageExtensions(fullProtoName, msg)

        val actualSimple = if (isTopLevel) simpleName else allocateUniqueSimpleName(simpleName, pkgClasses)

        for (ed in msg.enumTypeList) {
            enumRegistry["$fullProtoName.${ed.name}"] = ed
        }

        val mapEntries = HashMap<String, DescriptorProto>()
        for (nested in msg.nestedTypeList) {
            val nestedFull = "$fullProtoName.${nested.name}"
            if (nested.options.mapEntry) {
                mapEntries[nestedFull] = nested
            } else {
                registerMessageRecursive(
                    sourceFileName, isTargetFile, kotlinPackage, isProto2, isEditions,
                    nestedFull, "${actualSimple}_${nested.name}", false, nested, pkgClasses, registry, enumRegistry,
                )
            }
        }

        registry[fullProtoName] = MessageInfo(
            sourceFileName = sourceFileName,
            protoFullName = fullProtoName,
            simpleName = actualSimple,
            schemaTypeName = msg.name,
            kotlinPackage = kotlinPackage,
            isProto2 = isProto2,
            isEditions = isEditions,
            descriptor = msg,
            mapEntries = mapEntries,
        )
    }

    private fun resolveMessageGraph(
        info: MessageInfo,
        registry: MutableMap<String, MessageInfo>,
        enumRegistry: Map<String, EnumDescriptorProto>,
        unresolvedDepFiles: Map<String, FileDescriptorProto>,
        validatedDepFiles: MutableSet<String>,
        cache: MutableMap<String, ResolvedMessage>,
    ): ResolvedMessage {
        cache[info.protoFullName]?.let { return it }

        var curInfo = info
        if (validatedDepFiles.add(info.sourceFileName)) {
            val depFile = unresolvedDepFiles[info.sourceFileName]
            if (depFile != null) {
                val resolvedDep = EditionResolver.resolve(depFile)
                validateFileExtensions(resolvedDep)
                updateResolvedDependencyMessages(resolvedDep, registry)
                curInfo = registry[info.protoFullName] ?: info
            }
        }

        val desc = curInfo.descriptor
        validateMessageExtensions(curInfo.protoFullName, desc)
        val placeholder = ResolvedMessage(curInfo)
        cache[curInfo.protoFullName] = placeholder

        // Build real oneofs (skip synthetic proto3_optional oneofs)
        val realOneofByIndex = HashMap<Int, OneofInfo>()
        for (oi in 0 until desc.oneofDeclCount) {
            val isSynthetic = desc.fieldList.any { it.hasOneofIndex() && it.oneofIndex == oi && it.proto3Optional }
            if (isSynthetic) continue
            val od = desc.getOneofDecl(oi)
            val camel = safeCamelName(toCamelCase(od.name))
            val pascal = toPascalCase(od.name)
            val oiObj = OneofInfo(oi, od.name, camel, pascal)
            realOneofByIndex[oi] = oiObj
            placeholder.oneofs.add(oiObj)
        }

        val sortedFields = desc.fieldList.sortedBy { it.number }
        for (fd in sortedFields) {
            val num = fd.number
            if (num <= 0 || num > MAX_FIELD_NUMBER) {
                throw PluginValidationException("omnibuf: field number out of range ($num) on ${curInfo.protoFullName}.${fd.name}")
            }
            validateFieldSupported(curInfo, fd, registry, enumRegistry)

            val camel = safeCamelName(toCamelCase(fd.name))
            val pascal = toPascalCase(fd.name)

            // Check map field
            val mapEntry = if (fd.label == Label.LABEL_REPEATED && fd.type == Type.TYPE_MESSAGE) {
                curInfo.mapEntries[EditionResolver.normalizeTypeName(fd.typeName)]
            } else {
                null
            }
            if (mapEntry != null) {
                val kf = mapEntry.fieldList.first { it.number == 1 }
                val vf = mapEntry.fieldList.first { it.number == 2 }
                validateMapKeyType(curInfo, fd, kf)
                validateMapValueType(curInfo, fd, vf, registry, enumRegistry)
                val valSub = if (vf.type == Type.TYPE_MESSAGE) {
                    val subInfo = registry[EditionResolver.normalizeTypeName(vf.typeName)]!!
                    resolveMessageGraph(subInfo, registry, enumRegistry, unresolvedDepFiles, validatedDepFiles, cache).info
                } else {
                    null
                }
                placeholder.fields.add(
                    ResolvedField(
                        proto = fd,
                        number = num,
                        protoName = fd.name,
                        camelName = camel,
                        pascalName = pascal,
                        isMap = true,
                        isRepeated = false,
                        hasExplicitScalarPresence = false,
                        oneof = null,
                        mapKeyProto = kf,
                        mapValProto = vf,
                        subMessage = valSub,
                        defaultValue = FieldDefault.ZERO_OBJECT,
                    )
                )
                continue
            }

            val repeated = fd.label == Label.LABEL_REPEATED
            val oneof = if (!repeated && fd.hasOneofIndex() && !fd.proto3Optional) {
                realOneofByIndex[fd.oneofIndex]
            } else {
                null
            }
            if (oneof != null) {
                oneof.memberNumbers.add(num)
                oneof.memberWireMasks.add(wireMaskForType(fd.type))
            }

            val explicitScalarPresence = !repeated && fd.type != Type.TYPE_MESSAGE &&
                (oneof != null || fd.proto3Optional || curInfo.isProto2)

            val sub = if (fd.type == Type.TYPE_MESSAGE) {
                val subInfo = registry[EditionResolver.normalizeTypeName(fd.typeName)]!!
                resolveMessageGraph(subInfo, registry, enumRegistry, unresolvedDepFiles, validatedDepFiles, cache).info
            } else {
                null
            }

            val defaultVal = resolveFieldDefault(curInfo, fd, enumRegistry, repeated)
            placeholder.fields.add(
                ResolvedField(
                    proto = fd,
                    number = num,
                    protoName = fd.name,
                    camelName = camel,
                    pascalName = pascal,
                    isMap = false,
                    isRepeated = repeated,
                    hasExplicitScalarPresence = explicitScalarPresence,
                    oneof = oneof,
                    mapKeyProto = null,
                    mapValProto = null,
                    subMessage = sub,
                    defaultValue = defaultVal,
                )
            )
        }

        return placeholder
    }

    private fun updateResolvedDependencyMessages(resolvedFile: FileDescriptorProto, registry: MutableMap<String, MessageInfo>) {
        val protoPkg = resolvedFile.`package`
        val protoPrefix = if (protoPkg.isEmpty()) "." else ".$protoPkg."
        for (msg in resolvedFile.messageTypeList) {
            updateDepMsgRecursive(protoPrefix + msg.name, msg, registry)
        }
    }

    private fun updateDepMsgRecursive(fullProtoName: String, msg: DescriptorProto, registry: MutableMap<String, MessageInfo>) {
        if (msg.options.mapEntry) return
        val mapEntries = HashMap<String, DescriptorProto>()
        for (nested in msg.nestedTypeList) {
            val nf = "$fullProtoName.${nested.name}"
            if (nested.options.mapEntry) mapEntries[nf] = nested else updateDepMsgRecursive(nf, nested, registry)
        }
        registry[fullProtoName]?.let { old ->
            registry[fullProtoName] = old.copy(descriptor = msg, mapEntries = mapEntries)
        }
    }

    private fun validateFieldSupported(
        info: MessageInfo,
        fd: FieldDescriptorProto,
        registry: Map<String, MessageInfo>,
        enumRegistry: Map<String, EnumDescriptorProto>,
    ) {
        val qualified = "${info.protoFullName}.${fd.name}"
        if (fd.type == Type.TYPE_GROUP) throw PluginValidationException("omnibuf: proto2 groups are not supported: $qualified")
        if (fd.label == Label.LABEL_REQUIRED) throw PluginValidationException("omnibuf: required fields are not supported: $qualified")
        if (fd.type == Type.TYPE_MESSAGE) {
            val tn = EditionResolver.normalizeTypeName(fd.typeName)
            if (!info.mapEntries.containsKey(tn) && !registry.containsKey(tn)) {
                throw PluginValidationException("omnibuf: unresolved message type $tn on $qualified")
            }
        } else if (fd.type == Type.TYPE_ENUM) {
            val tn = EditionResolver.normalizeTypeName(fd.typeName)
            if (enumRegistry.isNotEmpty() && !enumRegistry.containsKey(tn)) {
                throw PluginValidationException("omnibuf: unresolved enum type $tn on $qualified")
            }
        }
    }

    private fun validateMapKeyType(info: MessageInfo, mapField: FieldDescriptorProto, kf: FieldDescriptorProto) {
        when (kf.type) {
            Type.TYPE_INT32, Type.TYPE_INT64, Type.TYPE_UINT32, Type.TYPE_UINT64,
            Type.TYPE_SINT32, Type.TYPE_SINT64, Type.TYPE_FIXED32, Type.TYPE_FIXED64,
            Type.TYPE_SFIXED32, Type.TYPE_SFIXED64, Type.TYPE_BOOL, Type.TYPE_STRING -> {}
            else -> throw PluginValidationException(
                "omnibuf: unsupported map key type ${kf.type} on ${info.protoFullName}.${mapField.name}"
            )
        }
    }

    private fun validateMapValueType(
        info: MessageInfo,
        mapField: FieldDescriptorProto,
        vf: FieldDescriptorProto,
        registry: Map<String, MessageInfo>,
        enumRegistry: Map<String, EnumDescriptorProto>,
    ) {
        val qualified = "${info.protoFullName}.${mapField.name}"
        if (vf.type == Type.TYPE_GROUP) throw PluginValidationException("omnibuf: proto2 groups are not supported in map values: $qualified")
        if (vf.type == Type.TYPE_MESSAGE) {
            val tn = EditionResolver.normalizeTypeName(vf.typeName)
            if (!registry.containsKey(tn)) throw PluginValidationException("omnibuf: unresolved map value message type $tn on $qualified")
        } else if (vf.type == Type.TYPE_ENUM) {
            val tn = EditionResolver.normalizeTypeName(vf.typeName)
            if (enumRegistry.isNotEmpty() && !enumRegistry.containsKey(tn)) {
                throw PluginValidationException("omnibuf: unresolved map value enum type $tn on $qualified")
            }
        }
    }

    private fun resolveFieldDefault(
        info: MessageInfo,
        fd: FieldDescriptorProto,
        enumRegistry: Map<String, EnumDescriptorProto>,
        isRepeated: Boolean,
    ): FieldDefault {
        if (isRepeated || fd.type == Type.TYPE_MESSAGE) return FieldDefault.ZERO_OBJECT
        val qualified = "${info.protoFullName}.${fd.name}"

        if (fd.type == Type.TYPE_ENUM) {
            val tn = EditionResolver.normalizeTypeName(fd.typeName)
            val ed = enumRegistry[tn]
            val num: Int = if (fd.hasDefaultValue()) {
                val dv = fd.defaultValue
                if (ed == null) throw PluginValidationException("omnibuf: unresolved enum type $tn on $qualified")
                ed.valueList.firstOrNull { it.name == dv }?.number
                    ?: throw PluginValidationException("omnibuf: unknown enum default \"$dv\" on $qualified")
            } else {
                if (ed != null && ed.valueCount > 0) ed.getValue(0).number else 0
            }
            val expr = if (num == Int.MIN_VALUE) "Int.MIN_VALUE" else num.toString()
            return FieldDefault(num != 0, expr)
        }

        if (!fd.hasDefaultValue()) {
            return when (fd.type) {
                Type.TYPE_INT32, Type.TYPE_SINT32, Type.TYPE_UINT32, Type.TYPE_FIXED32, Type.TYPE_SFIXED32 -> FieldDefault(false, "0")
                Type.TYPE_INT64, Type.TYPE_SINT64, Type.TYPE_UINT64, Type.TYPE_FIXED64, Type.TYPE_SFIXED64 -> FieldDefault(false, "0L")
                Type.TYPE_BOOL -> FieldDefault(false, "false")
                Type.TYPE_FLOAT -> FieldDefault(false, "0.0f")
                Type.TYPE_DOUBLE -> FieldDefault(false, "0.0")
                Type.TYPE_STRING -> FieldDefault(false, "\"\"")
                Type.TYPE_BYTES -> FieldDefault(false, "EMPTY_BYTES")
                else -> FieldDefault.ZERO_OBJECT
            }
        }

        val dv = fd.defaultValue
        try {
            return when (fd.type) {
                Type.TYPE_BOOL -> when (dv) {
                    "true" -> FieldDefault(true, "true")
                    "false" -> FieldDefault(false, "false")
                    else -> throw PluginValidationException("omnibuf: invalid boolean default \"$dv\" on $qualified")
                }
                Type.TYPE_INT32, Type.TYPE_SINT32, Type.TYPE_SFIXED32 -> {
                    val v = dv.toInt()
                    FieldDefault(v != 0, if (v == Int.MIN_VALUE) "Int.MIN_VALUE" else v.toString())
                }
                Type.TYPE_UINT32, Type.TYPE_FIXED32 -> {
                    val v = dv.toUInt().toInt()
                    val expr = if (v < 0) "0x${v.toUInt().toString(16)}.toInt()" else v.toString()
                    FieldDefault(v != 0, expr)
                }
                Type.TYPE_INT64, Type.TYPE_SINT64, Type.TYPE_SFIXED64 -> {
                    val v = dv.toLong()
                    FieldDefault(v != 0L, if (v == Long.MIN_VALUE) "Long.MIN_VALUE" else "${v}L")
                }
                Type.TYPE_UINT64, Type.TYPE_FIXED64 -> {
                    val v = dv.toULong().toLong()
                    val expr = if (v < 0L) "0x${v.toULong().toString(16)}UL.toLong()" else "${v}L"
                    FieldDefault(v != 0L, expr)
                }
                Type.TYPE_FLOAT -> {
                    val v = parseFloatDefault(dv)
                    val bits = v.toRawBits()
                    val expr = when {
                        v.isNaN() -> "Float.NaN"
                        v == Float.POSITIVE_INFINITY -> "Float.POSITIVE_INFINITY"
                        v == Float.NEGATIVE_INFINITY -> "Float.NEGATIVE_INFINITY"
                        bits == 0x8000_0000.toInt() -> "-0.0f"
                        bits == 0 -> "0.0f"
                        else -> "${v}f"
                    }
                    FieldDefault(bits != 0, expr)
                }
                Type.TYPE_DOUBLE -> {
                    val v = parseDoubleDefault(dv)
                    val bits = v.toRawBits()
                    val expr = when {
                        v.isNaN() -> "Double.NaN"
                        v == Double.POSITIVE_INFINITY -> "Double.POSITIVE_INFINITY"
                        v == Double.NEGATIVE_INFINITY -> "Double.NEGATIVE_INFINITY"
                        bits == Long.MIN_VALUE -> "-0.0"
                        bits == 0L -> "0.0"
                        else -> v.toString()
                    }
                    FieldDefault(bits != 0L, expr)
                }
                Type.TYPE_STRING -> if (dv.isEmpty()) FieldDefault(false, "\"\"") else FieldDefault(true, ktStringLiteral(dv))
                Type.TYPE_BYTES -> {
                    if (dv.isEmpty()) {
                        FieldDefault(false, "EMPTY_BYTES")
                    } else {
                        val raw = TextFormat.unescapeBytes(dv).toByteArray()
                        if (raw.isEmpty()) FieldDefault(false, "EMPTY_BYTES")
                        else FieldDefault(true, "DEFAULT_BYTES_${fd.number}.copyOf()", raw)
                    }
                }
                else -> throw PluginValidationException("omnibuf: unsupported default value on $qualified")
            }
        } catch (e: NumberFormatException) {
            throw PluginValidationException("omnibuf: invalid default value \"$dv\" on $qualified: ${e.message}")
        } catch (e: TextFormat.InvalidEscapeSequenceException) {
            throw PluginValidationException("omnibuf: invalid bytes default \"$dv\" on $qualified: ${e.message}")
        }
    }

    private fun parseFloatDefault(dv: String): Float = when (dv) {
        "inf", "+inf", "Infinity", "+Infinity" -> Float.POSITIVE_INFINITY
        "-inf", "-Infinity" -> Float.NEGATIVE_INFINITY
        "nan", "+nan", "-nan", "NaN", "+NaN", "-NaN" -> Float.NaN
        else -> dv.toFloat()
    }

    private fun parseDoubleDefault(dv: String): Double = when (dv) {
        "inf", "+inf", "Infinity", "+Infinity" -> Double.POSITIVE_INFINITY
        "-inf", "-Infinity" -> Double.NEGATIVE_INFINITY
        "nan", "+nan", "-nan", "NaN", "+NaN", "-NaN" -> Double.NaN
        else -> dv.toDouble()
    }

    // ========================================================================
    // Code Emission (Pure KMP commonMain Kotlin!)
    // ========================================================================

    private fun emitMessageFile(
        sourceFile: String,
        msg: ResolvedMessage,
        resolvedCache: Map<String, ResolvedMessage>,
    ): String {
        val sb = StringBuilder(8192)
        val info = msg.info
        sb.append("// Generated by protoc-gen-omnibuf-kt from $sourceFile. DO NOT EDIT.\n")
        sb.append("@file:Suppress(\"UNUSED_PARAMETER\", \"UNUSED_VARIABLE\", \"REDUNDANT_VISIBILITY_MODIFIER\", \"MemberVisibilityCanBePrivate\")\n\n")
        if (info.kotlinPackage.isNotEmpty()) {
            sb.append("package ${info.kotlinPackage}\n\n")
        }
        sb.append("import com.omnibuf.MarshalOptions\n")
        sb.append("import com.omnibuf.OmniBufException\n")
        sb.append("import com.omnibuf.OpaqueReader\n")
        sb.append("import com.omnibuf.OpaqueSplicer\n")
        sb.append("import com.omnibuf.PrefixVarint\n")
        sb.append("import com.omnibuf.SchemaMeta\n")
        sb.append("import com.omnibuf.UnmarshalOptions\n")
        sb.append("import com.omnibuf.WireDecoder\n")
        sb.append("import com.omnibuf.WireEncoder\n")
        sb.append("import com.omnibuf.WireType\n\n")

        emitModelClass(sb, msg, resolvedCache)
        sb.append('\n')
        emitOpaqueClass(sb, msg)
        return sb.toString()
    }

    private fun emitModelClass(
        sb: StringBuilder,
        msg: ResolvedMessage,
        resolvedCache: Map<String, ResolvedMessage>,
    ) {
        val info = msg.info
        val cls = info.modelClass
        sb.append("public class $cls {\n")

        // Presence tracking for explicit scalars
        val explicitFields = msg.fields.filter { it.hasExplicitScalarPresence && it.oneof == null }
        val explicitBitIndex = HashMap<Int, Int>()
        explicitFields.forEachIndexed { idx, f -> explicitBitIndex[f.number] = idx }
        val presenceWords = (explicitFields.size + 63) / 64
        for (w in 0 until presenceWords) {
            sb.append("    private var _hasBits$w: Long = 0L\n")
        }

        // Oneof case fields
        for (oo in msg.oneofs) {
            sb.append("    private var _${oo.camelName}Case: Int = 0\n")
        }

        // Backing fields
        for (f in msg.fields) {
            val ktType = fieldKotlinType(f)
            val initExpr = fieldInitExpr(f)
            sb.append("    private var _${f.camelName}: $ktType = $initExpr\n")
        }
        sb.append('\n')

        // Getters / Setters / Has / Clear
        for (oo in msg.oneofs) {
            sb.append("    public fun get${oo.pascalName}Case(): Int = _${oo.camelName}Case\n")
            sb.append("    public fun clear${oo.pascalName}(): $cls {\n")
            sb.append("        _${oo.camelName}Case = 0\n")
            for (f in msg.fields.filter { it.oneof == oo }) {
                sb.append("        _${f.camelName} = ${fieldInitExpr(f)}\n")
            }
            sb.append("        return this\n    }\n\n")
        }

        for (f in msg.fields) {
            val ktType = fieldKotlinType(f)
            if (f.isMap) {
                val kType = scalarKotlinType(f.mapKeyProto!!.type)
                val vType = mapValKotlinType(f)
                sb.append("    public fun get${f.pascalName}(): Map<$kType, $vType> = _${f.camelName}\n")
                sb.append("    public fun set${f.pascalName}(value: Map<$kType, $vType>): $cls {\n")
                sb.append("        _${f.camelName}.clear()\n")
                sb.append("        _${f.camelName}.putAll(value)\n")
                sb.append("        return this\n    }\n")
                sb.append("    public fun put${f.pascalName}(key: $kType, value: $vType): $cls {\n")
                sb.append("        _${f.camelName}[key] = value\n")
                sb.append("        return this\n    }\n")
                sb.append("    public fun clear${f.pascalName}(): $cls {\n")
                sb.append("        _${f.camelName}.clear()\n")
                sb.append("        return this\n    }\n\n")
            } else if (f.isRepeated) {
                val elemType = if (f.subMessage != null) f.subMessage.qualifiedModel else scalarKotlinType(f.proto.type)
                sb.append("    public fun get${f.pascalName}(): List<$elemType> = _${f.camelName}\n")
                sb.append("    public fun set${f.pascalName}(value: List<$elemType>): $cls {\n")
                sb.append("        _${f.camelName}.clear()\n")
                sb.append("        _${f.camelName}.addAll(value)\n")
                sb.append("        return this\n    }\n")
                sb.append("    public fun add${f.pascalName}(value: $elemType): $cls {\n")
                sb.append("        _${f.camelName}.add(value)\n")
                sb.append("        return this\n    }\n")
                sb.append("    public fun clear${f.pascalName}(): $cls {\n")
                sb.append("        _${f.camelName}.clear()\n")
                sb.append("        return this\n    }\n\n")
            } else if (f.subMessage != null) {
                val subType = f.subMessage.qualifiedModel
                if (f.oneof != null) {
                    val oo = f.oneof
                    sb.append("    public fun has${f.pascalName}(): Boolean = _${oo.camelName}Case == ${f.number} && _${f.camelName} != null\n")
                    sb.append("    public fun get${f.pascalName}(): $subType? = if (_${oo.camelName}Case == ${f.number}) _${f.camelName} else null\n")
                    sb.append("    public fun set${f.pascalName}(value: $subType?): $cls {\n")
                    sb.append("        clear${oo.pascalName}()\n")
                    sb.append("        if (value != null) {\n")
                    sb.append("            _${f.camelName} = value\n")
                    sb.append("            _${oo.camelName}Case = ${f.number}\n")
                    sb.append("        }\n")
                    sb.append("        return this\n    }\n")
                    sb.append("    public fun clear${f.pascalName}(): $cls {\n")
                    sb.append("        if (_${oo.camelName}Case == ${f.number}) clear${oo.pascalName}()\n")
                    sb.append("        return this\n    }\n\n")
                } else {
                    sb.append("    public fun has${f.pascalName}(): Boolean = _${f.camelName} != null\n")
                    sb.append("    public fun get${f.pascalName}(): $subType? = _${f.camelName}\n")
                    sb.append("    public fun set${f.pascalName}(value: $subType?): $cls {\n")
                    sb.append("        _${f.camelName} = value\n")
                    sb.append("        return this\n    }\n")
                    sb.append("    public fun clear${f.pascalName}(): $cls {\n")
                    sb.append("        _${f.camelName} = null\n")
                    sb.append("        return this\n    }\n\n")
                }
            } else {
                // Scalar field
                if (f.oneof != null) {
                    val oo = f.oneof
                    sb.append("    public fun has${f.pascalName}(): Boolean = _${oo.camelName}Case == ${f.number}\n")
                    sb.append("    public fun get${f.pascalName}(): $ktType = if (_${oo.camelName}Case == ${f.number}) _${f.camelName} else ${f.defaultValue.ktExpr}\n")
                    sb.append("    public fun set${f.pascalName}(value: $ktType): $cls {\n")
                    sb.append("        clear${oo.pascalName}()\n")
                    sb.append("        _${f.camelName} = value\n")
                    sb.append("        _${oo.camelName}Case = ${f.number}\n")
                    sb.append("        return this\n    }\n")
                    sb.append("    public fun clear${f.pascalName}(): $cls {\n")
                    sb.append("        if (_${oo.camelName}Case == ${f.number}) clear${oo.pascalName}()\n")
                    sb.append("        return this\n    }\n\n")
                } else if (f.hasExplicitScalarPresence) {
                    val bit = explicitBitIndex[f.number]!!
                    val w = bit / 64
                    val m = "1L shl ${bit % 64}"
                    sb.append("    public fun has${f.pascalName}(): Boolean = (_hasBits$w and ($m)) != 0L\n")
                    sb.append("    public fun get${f.pascalName}(): $ktType = if (has${f.pascalName}()) _${f.camelName} else ${f.defaultValue.ktExpr}\n")
                    sb.append("    public fun set${f.pascalName}(value: $ktType): $cls {\n")
                    sb.append("        _${f.camelName} = value\n")
                    sb.append("        _hasBits$w = _hasBits$w or ($m)\n")
                    sb.append("        return this\n    }\n")
                    sb.append("    public fun clear${f.pascalName}(): $cls {\n")
                    sb.append("        _${f.camelName} = ${f.defaultValue.ktExpr}\n")
                    sb.append("        _hasBits$w = _hasBits$w and ($m).inv()\n")
                    sb.append("        return this\n    }\n\n")
                } else {
                    sb.append("    public fun get${f.pascalName}(): $ktType = _${f.camelName}\n")
                    sb.append("    public fun set${f.pascalName}(value: $ktType): $cls {\n")
                    sb.append("        _${f.camelName} = value\n")
                    sb.append("        return this\n    }\n")
                    sb.append("    public fun clear${f.pascalName}(): $cls {\n")
                    sb.append("        _${f.camelName} = ${f.defaultValue.ktExpr}\n")
                    sb.append("        return this\n    }\n\n")
                }
            }
        }

        // reset()
        sb.append("    public fun reset() {\n")
        for (w in 0 until presenceWords) {
            sb.append("        _hasBits$w = 0L\n")
        }
        for (oo in msg.oneofs) {
            sb.append("        _${oo.camelName}Case = 0\n")
        }
        for (f in msg.fields) {
            if (f.isMap || f.isRepeated) {
                sb.append("        _${f.camelName}.clear()\n")
            } else {
                sb.append("        _${f.camelName} = ${fieldInitExpr(f)}\n")
            }
        }
        sb.append("    }\n\n")

        // encodeOmniBuf / encodeInto
        sb.append("    public fun encodeOmniBuf(options: MarshalOptions = MarshalOptions.DEFAULT): ByteArray {\n")
        sb.append("        val enc = WireEncoder.acquire()\n")
        sb.append("        if (options.selfDescribing) {\n")
        sb.append("            buildSchemaMetaForValue(this, 1)?.writeField0(enc, options.deterministic)\n")
        sb.append("        }\n")
        sb.append("        encodeInto(enc, options.deterministic)\n")
        sb.append("        return enc.toByteArray()\n")
        sb.append("    }\n\n")

        sb.append("    public fun encodeInto(enc: WireEncoder, deterministic: Boolean = false) {\n")
        for (f in msg.fields) {
            emitFieldEncode(sb, f, "        ")
        }
        sb.append("    }\n\n")

        // decodeFrom
        sb.append("    internal fun decodeFrom(dec: WireDecoder, depth: Int) {\n")
        sb.append("        if (depth > dec.maxNestingDepth) {\n")
        sb.append("            throw OmniBufException(\"omnibuf: nesting depth \$depth exceeds MaxNestingDepth (\${dec.maxNestingDepth})\")\n")
        sb.append("        }\n")
        sb.append("        while (dec.hasRemaining()) {\n")
        sb.append("            val tag = dec.readTag()\n")
        sb.append("            val fnum = (tag ushr 4).toInt()\n")
        sb.append("            val wt = (tag and 0x0FL).toInt()\n")
        sb.append("            if (fnum == 0) {\n")
        sb.append("                dec.skipOrValidateUnknown(0, wt, depth)\n")
        sb.append("                continue\n")
        sb.append("            }\n")
        sb.append("            when (fnum) {\n")
        for (f in msg.fields) {
            emitFieldDecodeCase(sb, f)
        }
        sb.append("                else -> dec.skipOrValidateUnknown(fnum, wt, depth)\n")
        sb.append("            }\n")
        sb.append("        }\n")
        sb.append("    }\n\n")

        // Companion object
        sb.append("    public companion object {\n")
        sb.append("        private val EMPTY_BYTES: ByteArray = ByteArray(0)\n")
        for (f in msg.fields) {
            val defBytes = f.defaultValue.defaultBytes
            if (defBytes != null && defBytes.isNotEmpty()) {
                sb.append("        private val DEFAULT_BYTES_${f.number}: ByteArray = byteArrayOf(")
                sb.append(defBytes.joinToString(", ") { "${it}.toByte()" })
                sb.append(")\n")
            }
        }
        sb.append('\n')
        sb.append("        public fun decodeOmniBuf(bytes: ByteArray, options: UnmarshalOptions = UnmarshalOptions.DEFAULT): $cls {\n")
        sb.append("            val msg = $cls()\n")
        sb.append("            unmarshalInto(bytes, msg, options)\n")
        sb.append("            return msg\n")
        sb.append("        }\n\n")

        sb.append("        public fun unmarshalInto(bytes: ByteArray, target: $cls, options: UnmarshalOptions = UnmarshalOptions.DEFAULT) {\n")
        sb.append("            target.reset()\n")
        sb.append("            val dec = WireDecoder(bytes, 0, bytes.size, options)\n")
        sb.append("            target.decodeFrom(dec, 0)\n")
        sb.append("        }\n\n")

        // schemaMeta() (static, cycle-safe) & buildSchemaMetaForValue()
        val isCyclic = isResolvedMessageCyclic(msg.info.protoFullName, resolvedCache, HashSet())
        sb.append("        public fun schemaMeta(schemaDepth: Int = 1): SchemaMeta? {\n")
        sb.append("            if (schemaDepth + 1 > WireDecoder.MAX_CONTAINER_DEPTH) return null\n")
        sb.append("            val fields = LinkedHashMap<Int, String>(${msg.fields.size})\n")
        for (f in msg.fields) {
            sb.append("            fields[${f.number}] = ${ktStringLiteral(f.protoName)}\n")
        }
        val childMsgFields = msg.fields.filter { it.subMessage != null }
        if (childMsgFields.isEmpty()) {
            sb.append("            return SchemaMeta(${ktStringLiteral(info.schemaTypeName)}, fields, emptyMap())\n")
        } else {
            sb.append("            val children = LinkedHashMap<Int, SchemaMeta>()\n")
            sb.append("            if (schemaDepth + 3 <= WireDecoder.MAX_CONTAINER_DEPTH) {\n")
            for (f in childMsgFields) {
                if (!isCyclic) {
                    sb.append("                ${f.subMessage!!.qualifiedModel}.schemaMeta(schemaDepth + 2)?.let { children[${f.number}] = it }\n")
                }
            }
            sb.append("            }\n")
            sb.append("            return SchemaMeta(${ktStringLiteral(info.schemaTypeName)}, fields, children)\n")
        }
        sb.append("        }\n\n")

        sb.append("        public fun buildSchemaMetaForValue(msg: $cls, schemaDepth: Int = 1): SchemaMeta? {\n")
        if (!isCyclic) {
            sb.append("            return schemaMeta(schemaDepth)\n")
        } else {
            sb.append("            if (schemaDepth + 1 > WireDecoder.MAX_CONTAINER_DEPTH) return null\n")
            sb.append("            val fields = LinkedHashMap<Int, String>(${msg.fields.size})\n")
            for (f in msg.fields) {
                sb.append("            fields[${f.number}] = ${ktStringLiteral(f.protoName)}\n")
            }
            sb.append("            val children = LinkedHashMap<Int, SchemaMeta>()\n")
            sb.append("            if (schemaDepth + 3 <= WireDecoder.MAX_CONTAINER_DEPTH) {\n")
            for (f in childMsgFields) {
                val subCls = f.subMessage!!.qualifiedModel
                if (f.isMap) {
                    sb.append("                var c${f.number}: SchemaMeta? = null\n")
                    sb.append("                for (v in msg._${f.camelName}.values) {\n")
                    sb.append("                    c${f.number} = SchemaMeta.merge(c${f.number}, $subCls.buildSchemaMetaForValue(v, schemaDepth + 2))\n")
                    sb.append("                }\n")
                    sb.append("                c${f.number}?.let { children[${f.number}] = it }\n")
                } else if (f.isRepeated) {
                    sb.append("                var c${f.number}: SchemaMeta? = null\n")
                    sb.append("                for (v in msg._${f.camelName}) {\n")
                    sb.append("                    c${f.number} = SchemaMeta.merge(c${f.number}, $subCls.buildSchemaMetaForValue(v, schemaDepth + 2))\n")
                    sb.append("                }\n")
                    sb.append("                c${f.number}?.let { children[${f.number}] = it }\n")
                } else {
                    sb.append("                msg.get${f.pascalName}()?.let { sub ->\n")
                    sb.append("                    $subCls.buildSchemaMetaForValue(sub, schemaDepth + 2)?.let { children[${f.number}] = it }\n")
                    sb.append("                }\n")
                }
            }
            sb.append("            }\n")
            sb.append("            return SchemaMeta(${ktStringLiteral(info.schemaTypeName)}, fields, children)\n")
        }
        sb.append("        }\n")
        sb.append("    }\n")
        sb.append("}\n")
    }

    private fun isResolvedMessageCyclic(
        fullName: String,
        cache: Map<String, ResolvedMessage>,
        active: MutableSet<String>,
    ): Boolean {
        if (!active.add(fullName)) return true
        try {
            val m = cache[fullName] ?: return false
            for (f in m.fields) {
                val sub = f.subMessage ?: continue
                if (isResolvedMessageCyclic(sub.protoFullName, cache, active)) return true
            }
            return false
        } finally {
            active.remove(fullName)
        }
    }

    private fun emitFieldEncode(sb: StringBuilder, f: ResolvedField, indent: String) {
        if (f.isMap) {
            val keyWT = wireTypeConst(f.mapKeyProto!!.type)
            val valWT = if (f.subMessage != null) "WireType.WIRE_SUB_MSG" else wireTypeConst(f.mapValProto!!.type)
            sb.append("${indent}if (_${f.camelName}.isNotEmpty()) {\n")
            sb.append("${indent}    val tok = enc.beginTypedMapFast(${f.number}, $keyWT, $valWT, _${f.camelName}.size)\n")
            sb.append("${indent}    for ((k, v) in WireEncoder.sortMapEntries(_${f.camelName}, $keyWT, deterministic)) {\n")
            sb.append("${indent}        ${emitWriteElementExpr(f.mapKeyProto.type, "k")}\n")
            if (f.subMessage != null) {
                sb.append("${indent}        val eTok = enc.beginInlineSubMsgFast()\n")
                sb.append("${indent}        v.encodeInto(enc, deterministic)\n")
                sb.append("${indent}        enc.endContainerAt(eTok)\n")
            } else {
                sb.append("${indent}        ${emitWriteElementExpr(f.mapValProto!!.type, "v")}\n")
            }
            sb.append("${indent}    }\n")
            sb.append("${indent}    enc.endContainerAt(tok)\n")
            sb.append("${indent}}\n")
            return
        }

        if (f.isRepeated) {
            sb.append("${indent}if (_${f.camelName}.isNotEmpty()) {\n")
            val cntExpr = "_${f.camelName}.size"
            if (f.subMessage != null) {
                val beginExpr = emitBeginTypedArrayExpr(f.number, "WireType.WIRE_SUB_MSG", cntExpr)
                sb.append("${indent}    val tok = $beginExpr\n")
                sb.append("${indent}    val list = _${f.camelName}\n")
                sb.append("${indent}    var i = 0\n")
                sb.append("${indent}    val n = list.size\n")
                sb.append("${indent}    while (i < n) {\n")
                sb.append("${indent}        val eTok = enc.beginInlineSubMsgFast()\n")
                sb.append("${indent}        list[i].encodeInto(enc, deterministic)\n")
                sb.append("${indent}        enc.endContainerAt(eTok)\n")
                sb.append("${indent}        i++\n")
                sb.append("${indent}    }\n")
                sb.append("${indent}    enc.endContainerAt(tok)\n")
            } else {
                val elemWT = wireTypeConst(f.proto.type)
                val beginExpr = emitBeginTypedArrayExpr(f.number, elemWT, cntExpr)
                sb.append("${indent}    val tok = $beginExpr\n")
                sb.append("${indent}    val list = _${f.camelName}\n")
                sb.append("${indent}    var i = 0\n")
                sb.append("${indent}    val n = list.size\n")
                sb.append("${indent}    while (i < n) {\n")
                sb.append("${indent}        ${emitWriteElementExpr(f.proto.type, "list[i]")}\n")
                sb.append("${indent}        i++\n")
                sb.append("${indent}    }\n")
                sb.append("${indent}    enc.endContainerAt(tok)\n")
            }
            sb.append("${indent}}\n")
            return
        }

        if (f.subMessage != null) {
            val beginSubExpr = emitBeginSubMsgExpr(f.number)
            sb.append("${indent}get${f.pascalName}()?.let { sub ->\n")
            sb.append("${indent}    val tok = $beginSubExpr\n")
            sb.append("${indent}    sub.encodeInto(enc, deterministic)\n")
            sb.append("${indent}    enc.endContainerAt(tok)\n")
            sb.append("${indent}}\n")
            return
        }

        // Scalar field
        val cond = if (f.oneof != null || f.hasExplicitScalarPresence) {
            "has${f.pascalName}()"
        } else {
            implicitNonZeroCond(f.proto.type, "_${f.camelName}")
        }
        sb.append("${indent}if ($cond) {\n")
        sb.append("${indent}    ${emitWriteFieldExpr(f.proto.type, f.number, "_${f.camelName}")}\n")
        sb.append("${indent}}\n")
    }

    private fun emitFieldDecodeCase(sb: StringBuilder, f: ResolvedField) {
        sb.append("                ${f.number} -> {\n")
        if (f.isMap) {
            val keyWT = wireTypeConst(f.mapKeyProto!!.type)
            val valWT = if (f.subMessage != null) "WireType.WIRE_SUB_MSG" else wireTypeConst(f.mapValProto!!.type)
            sb.append("                    if (wt != WireType.WIRE_MAP) {\n")
            sb.append("                        dec.skipOrValidateUnknown(fnum, wt, depth)\n")
            sb.append("                    } else {\n")
            sb.append("                        val st = dec.beginMap($keyWT, $valWT, depth)\n")
            sb.append("                        if (st >= 0L) {\n")
            sb.append("                            val cnt = st.toInt()\n")
            sb.append("                            val savedLim = (st ushr 32).toInt()\n")
            sb.append("                            for (i in 0 until cnt) {\n")
            sb.append("                                val k = ${emitReadElementExpr(f.mapKeyProto.type)}\n")
            if (f.subMessage != null) {
                sb.append("                                val eLim = dec.readLengthPrefixedLimit(0)\n")
                sb.append("                                val v = ${f.subMessage.qualifiedModel}()\n")
                sb.append("                                v.decodeFrom(dec, depth + 2)\n")
                sb.append("                                dec.endContainer(eLim)\n")
            } else {
                sb.append("                                val v = ${emitReadElementExpr(f.mapValProto!!.type)}\n")
            }
            sb.append("                                if (!_${f.camelName}.containsKey(k) && _${f.camelName}.size >= dec.maxCollectionElements) {\n")
            sb.append("                                    throw OmniBufException(\"omnibuf: accumulated WireMap count exceeds maxCollectionElements\")\n")
            sb.append("                                }\n")
            sb.append("                                _${f.camelName}[k] = v\n")
            sb.append("                            }\n")
            sb.append("                            dec.endContainer(savedLim)\n")
            sb.append("                        }\n")
            sb.append("                    }\n")
        } else if (f.isRepeated) {
            val elemWT = if (f.subMessage != null) "WireType.WIRE_SUB_MSG" else wireTypeConst(f.proto.type)
            sb.append("                    if (wt != WireType.WIRE_ARRAY) {\n")
            sb.append("                        dec.skipOrValidateUnknown(fnum, wt, depth)\n")
            sb.append("                    } else {\n")
            sb.append("                        val st = dec.beginArray($elemWT, depth)\n")
            sb.append("                        if (st >= 0L) {\n")
            sb.append("                            val cnt = st.toInt()\n")
            sb.append("                            val savedLim = (st ushr 32).toInt()\n")
            sb.append("                            if (_${f.camelName}.size.toLong() + cnt.toLong() > dec.maxCollectionElements.toLong()) {\n")
            sb.append("                                throw OmniBufException(\"omnibuf: accumulated WireArray count exceeds maxCollectionElements\")\n")
            sb.append("                            }\n")
            sb.append("                            _${f.camelName}.ensureCapacity(_${f.camelName}.size + cnt)\n")
            sb.append("                            for (i in 0 until cnt) {\n")
            if (f.subMessage != null) {
                sb.append("                                val eLim = dec.readLengthPrefixedLimit(0)\n")
                sb.append("                                val elem = ${f.subMessage.qualifiedModel}()\n")
                sb.append("                                elem.decodeFrom(dec, depth + 2)\n")
                sb.append("                                dec.endContainer(eLim)\n")
                sb.append("                                _${f.camelName}.add(elem)\n")
            } else {
                sb.append("                                _${f.camelName}.add(${emitReadElementExpr(f.proto.type)})\n")
            }
            sb.append("                            }\n")
            sb.append("                            dec.endContainer(savedLim)\n")
            sb.append("                        }\n")
            sb.append("                    }\n")
        } else if (f.subMessage != null) {
            val subCls = f.subMessage.qualifiedModel
            sb.append("                    if (wt != WireType.WIRE_SUB_MSG) {\n")
            sb.append("                        dec.skipOrValidateUnknown(fnum, wt, depth)\n")
            sb.append("                    } else {\n")
            sb.append("                        val savedLim = dec.readLengthPrefixedLimit(0)\n")
            if (f.oneof != null) {
                sb.append("                        val sub = if (_${f.oneof.camelName}Case == ${f.number} && _${f.camelName} != null) _${f.camelName}!! else $subCls().also { set${f.pascalName}(it) }\n")
            } else {
                sb.append("                        val sub = _${f.camelName} ?: $subCls().also { _${f.camelName} = it }\n")
            }
            sb.append("                        sub.decodeFrom(dec, depth + 1)\n")
            sb.append("                        dec.endContainer(savedLim)\n")
            sb.append("                    }\n")
        } else if (f.proto.type == Type.TYPE_BOOL) {
            sb.append("                    if (wt != WireType.WIRE_BOOL_FALSE && wt != WireType.WIRE_BOOL_TRUE) {\n")
            sb.append("                        dec.skipOrValidateUnknown(fnum, wt, depth)\n")
            sb.append("                    } else {\n")
            sb.append("                        set${f.pascalName}(wt == WireType.WIRE_BOOL_TRUE)\n")
            sb.append("                    }\n")
        } else {
            val expectedWT = wireTypeConst(f.proto.type)
            sb.append("                    if (wt != $expectedWT) {\n")
            sb.append("                        dec.skipOrValidateUnknown(fnum, wt, depth)\n")
            sb.append("                    } else {\n")
            sb.append("                        set${f.pascalName}(${emitReadSingularExpr(f.proto.type)})\n")
            sb.append("                    }\n")
        }
        sb.append("                }\n")
    }

    // ========================================================================
    // Opaque<Message> Lazy View & Splicer Emission
    // ========================================================================

    private fun emitOpaqueClass(sb: StringBuilder, msg: ResolvedMessage) {
        val info = msg.info
        val opCls = info.opaqueClass
        val maxField = msg.fields.maxOfOrNull { it.number } ?: 0
        val useBitMask = maxField < 64

        sb.append("public class $opCls(\n")
        sb.append("    private val buffer: ByteArray,\n")
        sb.append("    private val offset: Int = 0,\n")
        sb.append("    private val length: Int = buffer.size - offset,\n")
        sb.append(") {\n")
        sb.append("    init {\n")
        sb.append("        OpaqueReader.checkSliceBounds(buffer, offset, length)\n")
        sb.append("    }\n\n")

        if (useBitMask) {
            sb.append("    private var dirtyMask: Long = 0L\n")
            sb.append("    private fun isDirty(fnum: Int): Boolean = (dirtyMask and (1L shl fnum)) != 0L\n")
            sb.append("    private fun markDirty(fnum: Int) { dirtyMask = dirtyMask or (1L shl fnum) }\n")
        } else {
            sb.append("    private val dirtySet: MutableSet<Int> = HashSet()\n")
            sb.append("    private fun isDirty(fnum: Int): Boolean = dirtySet.contains(fnum)\n")
            sb.append("    private fun markDirty(fnum: Int) { dirtySet.add(fnum) }\n")
        }
        sb.append('\n')

        // Oneof dirty tracking
        for (oo in msg.oneofs) {
            sb.append("    private var _dirty_${oo.camelName}: Boolean = false\n")
            sb.append("    private var _val_${oo.camelName}Case: Int = 0\n")
        }

        // Dirty value slots
        for (f in msg.fields) {
            if (f.isMap) {
                val kType = scalarKotlinType(f.mapKeyProto!!.type)
                val vType = mapValKotlinType(f)
                sb.append("    private var _val_${f.camelName}: Map<$kType, $vType>? = null\n")
            } else if (f.isRepeated) {
                val elemType = if (f.subMessage != null) f.subMessage.qualifiedModel else scalarKotlinType(f.proto.type)
                sb.append("    private var _val_${f.camelName}: List<$elemType>? = null\n")
            } else if (f.subMessage != null) {
                sb.append("    private var _val_${f.camelName}: ${f.subMessage.qualifiedModel}? = null\n")
            } else {
                sb.append("    private var _present_${f.camelName}: Boolean = false\n")
                sb.append("    private var _val_${f.camelName}: ${fieldKotlinType(f)} = ${f.defaultValue.ktExpr}\n")
            }
        }
        sb.append('\n')

        // Oneof getters & clear
        for (oo in msg.oneofs) {
            val nums = oo.memberNumbers.joinToString(", ")
            val masks = oo.memberWireMasks.joinToString(", ")
            sb.append("    public fun get${oo.pascalName}Case(): Int {\n")
            sb.append("        if (_dirty_${oo.camelName}) return _val_${oo.camelName}Case\n")
            sb.append("        return OpaqueReader.findOneofCase(buffer, offset, length, intArrayOf($nums), intArrayOf($masks))\n")
            sb.append("    }\n")
            sb.append("    public fun clear${oo.pascalName}(): $opCls {\n")
            sb.append("        _dirty_${oo.camelName} = true\n")
            sb.append("        _val_${oo.camelName}Case = 0\n")
            for (f in msg.fields.filter { it.oneof == oo }) {
                sb.append("        markDirty(${f.number})\n")
                if (f.subMessage != null) {
                    sb.append("        _val_${f.camelName} = null\n")
                } else {
                    sb.append("        _present_${f.camelName} = false\n")
                    sb.append("        _val_${f.camelName} = ${f.defaultValue.ktExpr}\n")
                }
            }
            sb.append("        return this\n    }\n\n")
        }

        // Field getters, has*, setters, clear*
        for (f in msg.fields) {
            emitOpaqueFieldAccessors(sb, opCls, f)
        }

        // marshal() & marshalValidated()
        emitOpaqueMarshal(sb, msg, useBitMask, maxField)

        sb.append("    public companion object {\n")
        sb.append("        private val EMPTY_BYTES: ByteArray = ByteArray(0)\n")
        for (f in msg.fields) {
            val defBytes = f.defaultValue.defaultBytes
            if (defBytes != null && defBytes.isNotEmpty()) {
                sb.append("        private val DEFAULT_BYTES_${f.number}: ByteArray = byteArrayOf(")
                sb.append(defBytes.joinToString(", ") { "${it}.toByte()" })
                sb.append(")\n")
            }
        }
        sb.append("    }\n")
        sb.append("}\n")
    }

    private fun emitOpaqueFieldAccessors(sb: StringBuilder, opCls: String, f: ResolvedField) {
        if (f.isMap) {
            val kType = scalarKotlinType(f.mapKeyProto!!.type)
            val vType = mapValKotlinType(f)
            val keyWT = wireTypeConst(f.mapKeyProto.type)
            val valWT = if (f.subMessage != null) "WireType.WIRE_SUB_MSG" else wireTypeConst(f.mapValProto!!.type)
            sb.append("    public fun get${f.pascalName}(): Map<$kType, $vType> {\n")
            sb.append("        if (isDirty(${f.number})) return _val_${f.camelName} ?: emptyMap()\n")
            sb.append("        return OpaqueReader.readMap(\n")
            sb.append("            buffer, offset, length, ${f.number}, $keyWT, $valWT,\n")
            sb.append("            { dec -> ${emitReadElementExpr(f.mapKeyProto.type)} },\n")
            if (f.subMessage != null) {
                sb.append("            { dec ->\n")
                sb.append("                val lim = dec.readLengthPrefixedLimit(0)\n")
                sb.append("                val m = ${f.subMessage.qualifiedModel}()\n")
                sb.append("                m.decodeFrom(dec, 2)\n")
                sb.append("                dec.endContainer(lim)\n")
                sb.append("                m\n")
                sb.append("            },\n")
            } else {
                sb.append("            { dec -> ${emitReadElementExpr(f.mapValProto!!.type)} },\n")
            }
            sb.append("        )\n    }\n")
            sb.append("    public fun set${f.pascalName}(value: Map<$kType, $vType>): $opCls {\n")
            sb.append("        _val_${f.camelName} = LinkedHashMap(value)\n")
            sb.append("        markDirty(${f.number})\n")
            sb.append("        return this\n    }\n")
            sb.append("    public fun clear${f.pascalName}(): $opCls {\n")
            sb.append("        _val_${f.camelName} = emptyMap()\n")
            sb.append("        markDirty(${f.number})\n")
            sb.append("        return this\n    }\n\n")
            return
        }

        if (f.isRepeated) {
            val elemType = if (f.subMessage != null) f.subMessage.qualifiedModel else scalarKotlinType(f.proto.type)
            val elemWT = if (f.subMessage != null) "WireType.WIRE_SUB_MSG" else wireTypeConst(f.proto.type)
            sb.append("    public fun get${f.pascalName}(): List<$elemType> {\n")
            sb.append("        if (isDirty(${f.number})) return _val_${f.camelName} ?: emptyList()\n")
            sb.append("        return OpaqueReader.readArray(\n")
            sb.append("            buffer, offset, length, ${f.number}, $elemWT,\n")
            if (f.subMessage != null) {
                sb.append("            { dec ->\n")
                sb.append("                val lim = dec.readLengthPrefixedLimit(0)\n")
                sb.append("                val m = ${f.subMessage.qualifiedModel}()\n")
                sb.append("                m.decodeFrom(dec, 2)\n")
                sb.append("                dec.endContainer(lim)\n")
                sb.append("                m\n")
                sb.append("            },\n")
            } else {
                sb.append("            { dec -> ${emitReadElementExpr(f.proto.type)} },\n")
            }
            sb.append("        )\n    }\n")
            sb.append("    public fun set${f.pascalName}(value: List<$elemType>): $opCls {\n")
            sb.append("        _val_${f.camelName} = ArrayList(value)\n")
            sb.append("        markDirty(${f.number})\n")
            sb.append("        return this\n    }\n")
            sb.append("    public fun clear${f.pascalName}(): $opCls {\n")
            sb.append("        _val_${f.camelName} = emptyList()\n")
            sb.append("        markDirty(${f.number})\n")
            sb.append("        return this\n    }\n\n")
            return
        }

        if (f.subMessage != null) {
            val subOp = f.subMessage.qualifiedOpaque
            val subModel = f.subMessage.qualifiedModel
            if (f.oneof != null) {
                val oo = f.oneof
                sb.append("    public fun has${f.pascalName}(): Boolean = get${oo.pascalName}Case() == ${f.number}\n")
                sb.append("    public fun get${f.pascalName}(): $subOp? {\n")
                sb.append("        if (get${oo.pascalName}Case() != ${f.number}) return null\n")
                sb.append("        if (isDirty(${f.number})) {\n")
                sb.append("            val m = _val_${f.camelName} ?: return null\n")
                sb.append("            val b = m.encodeOmniBuf()\n")
                sb.append("            return $subOp(b, 0, b.size)\n")
                sb.append("        }\n")
                val nums = oo.memberNumbers.joinToString(", ")
                val masks = oo.memberWireMasks.joinToString(", ")
                sb.append("        return OpaqueReader.readOneofSubMsg(buffer, offset, length, ${f.number}, intArrayOf($nums), intArrayOf($masks)) { b, o, l -> $subOp(b, o, l) }\n")
                sb.append("    }\n")
                sb.append("    public fun set${f.pascalName}(value: $subModel?): $opCls {\n")
                sb.append("        clear${oo.pascalName}()\n")
                sb.append("        if (value != null) {\n")
                sb.append("            _val_${f.camelName} = value\n")
                sb.append("            _val_${oo.camelName}Case = ${f.number}\n")
                sb.append("        }\n")
                sb.append("        return this\n    }\n")
                sb.append("    public fun clear${f.pascalName}(): $opCls {\n")
                sb.append("        if (get${oo.pascalName}Case() == ${f.number}) clear${oo.pascalName}()\n")
                sb.append("        return this\n    }\n\n")
            } else {
                sb.append("    public fun has${f.pascalName}(): Boolean {\n")
                sb.append("        if (isDirty(${f.number})) return _val_${f.camelName} != null\n")
                sb.append("        return OpaqueReader.hasField(buffer, offset, length, ${f.number}, 1 shl WireType.WIRE_SUB_MSG)\n")
                sb.append("    }\n")
                sb.append("    public fun get${f.pascalName}(): $subOp? {\n")
                sb.append("        if (isDirty(${f.number})) {\n")
                sb.append("            val m = _val_${f.camelName} ?: return null\n")
                sb.append("            val b = m.encodeOmniBuf()\n")
                sb.append("            return $subOp(b, 0, b.size)\n")
                sb.append("        }\n")
                sb.append("        return OpaqueReader.readSubMsg(buffer, offset, length, ${f.number}) { b, o, l -> $subOp(b, o, l) }\n")
                sb.append("    }\n")
                sb.append("    public fun set${f.pascalName}(value: $subModel?): $opCls {\n")
                sb.append("        _val_${f.camelName} = value\n")
                sb.append("        markDirty(${f.number})\n")
                sb.append("        return this\n    }\n")
                sb.append("    public fun clear${f.pascalName}(): $opCls {\n")
                sb.append("        _val_${f.camelName} = null\n")
                sb.append("        markDirty(${f.number})\n")
                sb.append("        return this\n    }\n\n")
            }
            return
        }

        // Scalar field on Opaque view
        val ktType = fieldKotlinType(f)
        val wireMask = wireMaskForType(f.proto.type)
        val readerCall = emitOpaqueScalarRead(f.proto.type, f.number, f.defaultValue.ktExpr)
        if (f.oneof != null) {
            val oo = f.oneof
            sb.append("    public fun has${f.pascalName}(): Boolean = get${oo.pascalName}Case() == ${f.number}\n")
            sb.append("    public fun get${f.pascalName}(): $ktType {\n")
            sb.append("        if (get${oo.pascalName}Case() != ${f.number}) return ${f.defaultValue.ktExpr}\n")
            sb.append("        if (isDirty(${f.number})) return _val_${f.camelName}\n")
            sb.append("        return $readerCall\n")
            sb.append("    }\n")
            sb.append("    public fun set${f.pascalName}(value: $ktType): $opCls {\n")
            sb.append("        clear${oo.pascalName}()\n")
            sb.append("        _val_${f.camelName} = value\n")
            sb.append("        _present_${f.camelName} = true\n")
            sb.append("        _val_${oo.camelName}Case = ${f.number}\n")
            sb.append("        return this\n    }\n")
            sb.append("    public fun clear${f.pascalName}(): $opCls {\n")
            sb.append("        if (get${oo.pascalName}Case() == ${f.number}) clear${oo.pascalName}()\n")
            sb.append("        return this\n    }\n\n")
        } else {
            if (f.hasExplicitScalarPresence) {
                sb.append("    public fun has${f.pascalName}(): Boolean {\n")
                sb.append("        if (isDirty(${f.number})) return _present_${f.camelName}\n")
                sb.append("        return OpaqueReader.hasField(buffer, offset, length, ${f.number}, $wireMask)\n")
                sb.append("    }\n")
            }
            sb.append("    public fun get${f.pascalName}(): $ktType {\n")
            sb.append("        if (isDirty(${f.number})) return if (_present_${f.camelName}) _val_${f.camelName} else ${f.defaultValue.ktExpr}\n")
            sb.append("        return $readerCall\n")
            sb.append("    }\n")
            sb.append("    public fun set${f.pascalName}(value: $ktType): $opCls {\n")
            sb.append("        _val_${f.camelName} = value\n")
            sb.append("        _present_${f.camelName} = true\n")
            sb.append("        markDirty(${f.number})\n")
            sb.append("        return this\n    }\n")
            sb.append("    public fun clear${f.pascalName}(): $opCls {\n")
            sb.append("        _val_${f.camelName} = ${f.defaultValue.ktExpr}\n")
            sb.append("        _present_${f.camelName} = false\n")
            sb.append("        markDirty(${f.number})\n")
            sb.append("        return this\n    }\n\n")
        }
    }

    private fun emitOpaqueMarshal(sb: StringBuilder, msg: ResolvedMessage, useBitMask: Boolean, maxField: Int) {
        sb.append("    private fun writeDirtyField(enc: WireEncoder, fnum: Int, deterministic: Boolean) {\n")
        sb.append("        when (fnum) {\n")
        for (f in msg.fields) {
            sb.append("            ${f.number} -> {\n")
            if (f.isMap) {
                val keyWT = wireTypeConst(f.mapKeyProto!!.type)
                val valWT = if (f.subMessage != null) "WireType.WIRE_SUB_MSG" else wireTypeConst(f.mapValProto!!.type)
                sb.append("                val m = _val_${f.camelName}\n")
                sb.append("                if (m != null && m.isNotEmpty()) {\n")
                sb.append("                    val tok = enc.beginTypedMapFast(${f.number}, $keyWT, $valWT, m.size)\n")
                sb.append("                    for ((k, v) in WireEncoder.sortMapEntries(m, $keyWT, deterministic)) {\n")
                sb.append("                        ${emitWriteElementExpr(f.mapKeyProto.type, "k")}\n")
                if (f.subMessage != null) {
                    sb.append("                        val eTok = enc.beginInlineSubMsgFast()\n")
                    sb.append("                        v.encodeInto(enc, deterministic)\n")
                    sb.append("                        enc.endContainerAt(eTok)\n")
                } else {
                    sb.append("                        ${emitWriteElementExpr(f.mapValProto!!.type, "v")}\n")
                }
                sb.append("                    }\n")
                sb.append("                    enc.endContainerAt(tok)\n")
                sb.append("                }\n")
            } else if (f.isRepeated) {
                val elemWT = if (f.subMessage != null) "WireType.WIRE_SUB_MSG" else wireTypeConst(f.proto.type)
                sb.append("                val list = _val_${f.camelName}\n")
                sb.append("                if (list != null && list.isNotEmpty()) {\n")
                sb.append("                    val tok = enc.beginTypedArrayFast(${f.number}, $elemWT, list.size)\n")
                sb.append("                    for (elem in list) {\n")
                if (f.subMessage != null) {
                    sb.append("                        val eTok = enc.beginInlineSubMsgFast()\n")
                    sb.append("                        elem.encodeInto(enc, deterministic)\n")
                    sb.append("                        enc.endContainerAt(eTok)\n")
                } else {
                    sb.append("                        ${emitWriteElementExpr(f.proto.type, "elem")}\n")
                }
                sb.append("                    }\n")
                sb.append("                    enc.endContainerAt(tok)\n")
                sb.append("                }\n")
            } else if (f.subMessage != null) {
                sb.append("                val sub = _val_${f.camelName}\n")
                sb.append("                if (sub != null) {\n")
                sb.append("                    val tok = enc.beginSubMsgFast(${f.number})\n")
                sb.append("                    sub.encodeInto(enc, deterministic)\n")
                sb.append("                    enc.endContainerAt(tok)\n")
                sb.append("                }\n")
            } else {
                val emitCond = if (f.oneof != null || f.hasExplicitScalarPresence) {
                    "_present_${f.camelName}"
                } else {
                    "_present_${f.camelName} && ${implicitNonZeroCond(f.proto.type, "_val_${f.camelName}")}"
                }
                sb.append("                if ($emitCond) {\n")
                sb.append("                    ${emitWriteFieldExpr(f.proto.type, f.number, "_val_${f.camelName}")}\n")
                sb.append("                }\n")
            }
            sb.append("            }\n")
        }
        sb.append("        }\n")
        sb.append("    }\n\n")

        if (useBitMask) {
            sb.append("    public fun marshal(deterministic: Boolean = false): ByteArray =\n")
            sb.append("        OpaqueSplicer.spliceFields(buffer, offset, length, dirtyMask, $maxField, { enc, f -> writeDirtyField(enc, f, deterministic) })\n\n")
            sb.append("    public fun marshalValidated(deterministic: Boolean = true): ByteArray =\n")
            sb.append("        OpaqueSplicer.spliceFieldsValidated(buffer, offset, length, dirtyMask, $maxField, { enc, f -> writeDirtyField(enc, f, deterministic) })\n\n")
        } else {
            sb.append("    public fun marshal(deterministic: Boolean = false): ByteArray =\n")
            sb.append("        OpaqueSplicer.spliceFields(buffer, offset, length, dirtySet, { enc, f -> writeDirtyField(enc, f, deterministic) })\n\n")
            sb.append("    public fun marshalValidated(deterministic: Boolean = true): ByteArray =\n")
            sb.append("        OpaqueSplicer.spliceFieldsValidated(buffer, offset, length, dirtySet, { enc, f -> writeDirtyField(enc, f, deterministic) })\n\n")
        }
    }

    // ========================================================================
    // Type & Expression Helpers
    // ========================================================================

    private fun fieldKotlinType(f: ResolvedField): String = when {
        f.isMap -> "LinkedHashMap<${scalarKotlinType(f.mapKeyProto!!.type)}, ${mapValKotlinType(f)}>"
        f.isRepeated -> "ArrayList<${if (f.subMessage != null) f.subMessage.qualifiedModel else scalarKotlinType(f.proto.type)}>"
        f.subMessage != null -> "${f.subMessage.qualifiedModel}?"
        else -> scalarKotlinType(f.proto.type)
    }

    private fun mapValKotlinType(f: ResolvedField): String =
        if (f.subMessage != null) f.subMessage.qualifiedModel else scalarKotlinType(f.mapValProto!!.type)

    private fun fieldInitExpr(f: ResolvedField): String = when {
        f.isMap -> "LinkedHashMap()"
        f.isRepeated -> "ArrayList()"
        f.subMessage != null -> "null"
        else -> f.defaultValue.ktExpr
    }

    private fun scalarKotlinType(type: Type): String = when (type) {
        Type.TYPE_INT32, Type.TYPE_SINT32, Type.TYPE_UINT32, Type.TYPE_FIXED32, Type.TYPE_SFIXED32, Type.TYPE_ENUM -> "Int"
        Type.TYPE_INT64, Type.TYPE_SINT64, Type.TYPE_UINT64, Type.TYPE_FIXED64, Type.TYPE_SFIXED64 -> "Long"
        Type.TYPE_BOOL -> "Boolean"
        Type.TYPE_FLOAT -> "Float"
        Type.TYPE_DOUBLE -> "Double"
        Type.TYPE_STRING -> "String"
        Type.TYPE_BYTES -> "ByteArray"
        else -> throw PluginValidationException("omnibuf: unsupported scalar type $type")
    }

    private fun wireTypeConst(type: Type): String = when (type) {
        Type.TYPE_UINT32, Type.TYPE_UINT64 -> "WireType.WIRE_UINT"
        Type.TYPE_INT32, Type.TYPE_INT64, Type.TYPE_SINT32, Type.TYPE_SINT64, Type.TYPE_ENUM -> "WireType.WIRE_SINT"
        Type.TYPE_BOOL -> "WireType.WIRE_BOOL_FALSE"
        Type.TYPE_FIXED32 -> "WireType.WIRE_FIXED32"
        Type.TYPE_SFIXED32 -> "WireType.WIRE_SFIXED32"
        Type.TYPE_FLOAT -> "WireType.WIRE_FLOAT32"
        Type.TYPE_FIXED64 -> "WireType.WIRE_FIXED64"
        Type.TYPE_SFIXED64 -> "WireType.WIRE_SFIXED64"
        Type.TYPE_DOUBLE -> "WireType.WIRE_FLOAT64"
        Type.TYPE_STRING -> "WireType.WIRE_STRING"
        Type.TYPE_BYTES -> "WireType.WIRE_BYTES"
        Type.TYPE_MESSAGE -> "WireType.WIRE_SUB_MSG"
        else -> throw PluginValidationException("omnibuf: unsupported type $type")
    }

    private fun wireMaskForType(type: Type): Int = when (type) {
        Type.TYPE_BOOL -> (1 shl WireType.WIRE_BOOL_FALSE) or (1 shl WireType.WIRE_BOOL_TRUE)
        Type.TYPE_UINT32, Type.TYPE_UINT64 -> 1 shl WireType.WIRE_UINT
        Type.TYPE_INT32, Type.TYPE_INT64, Type.TYPE_SINT32, Type.TYPE_SINT64, Type.TYPE_ENUM -> 1 shl WireType.WIRE_SINT
        Type.TYPE_FIXED32 -> 1 shl WireType.WIRE_FIXED32
        Type.TYPE_SFIXED32 -> 1 shl WireType.WIRE_SFIXED32
        Type.TYPE_FLOAT -> 1 shl WireType.WIRE_FLOAT32
        Type.TYPE_FIXED64 -> 1 shl WireType.WIRE_FIXED64
        Type.TYPE_SFIXED64 -> 1 shl WireType.WIRE_SFIXED64
        Type.TYPE_DOUBLE -> 1 shl WireType.WIRE_FLOAT64
        Type.TYPE_STRING -> 1 shl WireType.WIRE_STRING
        Type.TYPE_BYTES -> 1 shl WireType.WIRE_BYTES
        Type.TYPE_MESSAGE -> 1 shl WireType.WIRE_SUB_MSG
        else -> throw PluginValidationException("omnibuf: unsupported type $type")
    }

    private fun implicitNonZeroCond(type: Type, expr: String): String = when (type) {
        Type.TYPE_INT32, Type.TYPE_SINT32, Type.TYPE_UINT32, Type.TYPE_FIXED32, Type.TYPE_SFIXED32, Type.TYPE_ENUM -> "$expr != 0"
        Type.TYPE_INT64, Type.TYPE_SINT64, Type.TYPE_UINT64, Type.TYPE_FIXED64, Type.TYPE_SFIXED64 -> "$expr != 0L"
        Type.TYPE_BOOL -> expr
        Type.TYPE_FLOAT -> "$expr.toRawBits() != 0"
        Type.TYPE_DOUBLE -> "$expr.toRawBits() != 0L"
        Type.TYPE_STRING -> "$expr.isNotEmpty()"
        Type.TYPE_BYTES -> "$expr.isNotEmpty()"
        else -> "$expr != null"
    }

    private fun tag1B(fnum: Int, wt: Int): String = "(${((((fnum shl 4) or wt) shl 1) or 1).toByte()}).toByte()"

    private fun tag2B(fnum: Int, wt: Int): String = "(${((((fnum shl 4) or wt) shl 2) or 2).toShort()}).toShort()"

    private fun emitBeginSubMsgExpr(fnum: Int): String = when (fnum) {
        in 1..7 -> "enc.beginSubMsg1BTag(${tag1B(fnum, 12)})"
        in 8..1023 -> "enc.beginSubMsg2BTag(${tag2B(fnum, 12)})"
        else -> "enc.beginSubMsgFast($fnum)"
    }

    private fun emitBeginTypedArrayExpr(fnum: Int, elemWTConst: String, cntExpr: String): String = when (fnum) {
        in 1..7 -> "enc.beginTypedArray1BTag(${tag1B(fnum, 13)}, $elemWTConst.toByte(), $cntExpr)"
        in 8..1023 -> "enc.beginTypedArray2BTag(${tag2B(fnum, 13)}, $elemWTConst.toByte(), $cntExpr)"
        else -> "enc.beginTypedArrayFast($fnum, $elemWTConst, $cntExpr)"
    }

    private fun emitWriteFieldExpr(type: Type, fnum: Int, v: String): String = when (type) {
        Type.TYPE_UINT32 -> when (fnum) {
            in 1..7 -> "enc.writeUint321BTag(${tag1B(fnum, 0)}, $v)"
            in 8..1023 -> "enc.writeUint322BTag(${tag2B(fnum, 0)}, $v)"
            else -> "enc.writeUint32($fnum, $v)"
        }
        Type.TYPE_UINT64 -> when (fnum) {
            in 1..7 -> "enc.writeUint1BTag(${tag1B(fnum, 0)}, $v)"
            in 8..1023 -> "enc.writeUint2BTag(${tag2B(fnum, 0)}, $v)"
            else -> "enc.writeUint($fnum, $v)"
        }
        Type.TYPE_INT32, Type.TYPE_SINT32, Type.TYPE_ENUM -> when (fnum) {
            in 1..7 -> "enc.writeSint321BTag(${tag1B(fnum, 1)}, $v)"
            in 8..1023 -> "enc.writeSint322BTag(${tag2B(fnum, 1)}, $v)"
            else -> "enc.writeSint32($fnum, $v)"
        }
        Type.TYPE_INT64, Type.TYPE_SINT64 -> when (fnum) {
            in 1..7 -> "enc.writeSint1BTag(${tag1B(fnum, 1)}, $v)"
            in 8..1023 -> "enc.writeSint2BTag(${tag2B(fnum, 1)}, $v)"
            else -> "enc.writeSint($fnum, $v)"
        }
        Type.TYPE_BOOL -> when (fnum) {
            in 1..7 -> "enc.writeBool1BTag(${tag1B(fnum, 2)}, ${tag1B(fnum, 3)}, $v)"
            in 8..1023 -> "enc.writeBool2BTag(${tag2B(fnum, 2)}, ${tag2B(fnum, 3)}, $v)"
            else -> "enc.writeBool($fnum, $v)"
        }
        Type.TYPE_FIXED32 -> when (fnum) {
            in 1..7 -> "enc.writeFixed321BTag(${tag1B(fnum, 4)}, $v)"
            in 8..1023 -> "enc.writeFixed322BTag(${tag2B(fnum, 4)}, $v)"
            else -> "enc.writeFixed32($fnum, $v)"
        }
        Type.TYPE_SFIXED32 -> when (fnum) {
            in 1..7 -> "enc.writeFixed321BTag(${tag1B(fnum, 6)}, $v)"
            in 8..1023 -> "enc.writeFixed322BTag(${tag2B(fnum, 6)}, $v)"
            else -> "enc.writeSfixed32($fnum, $v)"
        }
        Type.TYPE_FLOAT -> when (fnum) {
            in 1..7 -> "enc.writeFloat321BTag(${tag1B(fnum, 8)}, $v)"
            in 8..1023 -> "enc.writeFloat322BTag(${tag2B(fnum, 8)}, $v)"
            else -> "enc.writeFloat32($fnum, $v)"
        }
        Type.TYPE_FIXED64 -> when (fnum) {
            in 1..7 -> "enc.writeFixed641BTag(${tag1B(fnum, 5)}, $v)"
            in 8..1023 -> "enc.writeFixed642BTag(${tag2B(fnum, 5)}, $v)"
            else -> "enc.writeFixed64($fnum, $v)"
        }
        Type.TYPE_SFIXED64 -> when (fnum) {
            in 1..7 -> "enc.writeFixed641BTag(${tag1B(fnum, 7)}, $v)"
            in 8..1023 -> "enc.writeFixed642BTag(${tag2B(fnum, 7)}, $v)"
            else -> "enc.writeSfixed64($fnum, $v)"
        }
        Type.TYPE_DOUBLE -> when (fnum) {
            in 1..7 -> "enc.writeFloat641BTag(${tag1B(fnum, 9)}, $v)"
            in 8..1023 -> "enc.writeFloat642BTag(${tag2B(fnum, 9)}, $v)"
            else -> "enc.writeFloat64($fnum, $v)"
        }
        Type.TYPE_STRING -> when (fnum) {
            in 1..7 -> "enc.writeString1BTag(${tag1B(fnum, 10)}, $v)"
            in 8..1023 -> "enc.writeString2BTag(${tag2B(fnum, 10)}, $v)"
            else -> "enc.writeString($fnum, $v)"
        }
        Type.TYPE_BYTES -> "enc.writeBytes($fnum, $v)"
        else -> throw PluginValidationException("omnibuf: unsupported write field type $type")
    }

    private fun emitWriteElementExpr(type: Type, v: String): String = when (type) {
        Type.TYPE_UINT32 -> "enc.writeVarint($v.toLong() and 0xFFFF_FFFFL)"
        Type.TYPE_UINT64 -> "enc.writeVarint($v)"
        Type.TYPE_INT32, Type.TYPE_SINT32, Type.TYPE_ENUM -> "enc.writeVarint(PrefixVarint.encodeZigZag32($v))"
        Type.TYPE_INT64, Type.TYPE_SINT64 -> "enc.writeVarint(PrefixVarint.encodeZigZag64($v))"
        Type.TYPE_BOOL -> "enc.writeRawByte(if ($v) 1 else 0)"
        Type.TYPE_FIXED32, Type.TYPE_SFIXED32 -> "enc.writeInlineFixed32($v)"
        Type.TYPE_FLOAT -> "enc.writeInlineFixed32($v.toRawBits())"
        Type.TYPE_FIXED64, Type.TYPE_SFIXED64 -> "enc.writeInlineFixed64($v)"
        Type.TYPE_DOUBLE -> "enc.writeInlineFixed64($v.toRawBits())"
        Type.TYPE_STRING -> "enc.writeStringElement($v)"
        Type.TYPE_BYTES -> "enc.writeBytesElement($v)"
        else -> throw PluginValidationException("omnibuf: unsupported write element type $type")
    }

    private fun emitReadSingularExpr(type: Type): String = when (type) {
        Type.TYPE_UINT32 -> "dec.readUint32()"
        Type.TYPE_UINT64 -> "dec.readUint64()"
        Type.TYPE_INT32, Type.TYPE_SINT32, Type.TYPE_ENUM -> "dec.readSint32()"
        Type.TYPE_INT64, Type.TYPE_SINT64 -> "dec.readSint64()"
        Type.TYPE_FIXED32 -> "dec.readFixed32()"
        Type.TYPE_SFIXED32 -> "dec.readSfixed32()"
        Type.TYPE_FLOAT -> "dec.readFloat32()"
        Type.TYPE_FIXED64 -> "dec.readFixed64()"
        Type.TYPE_SFIXED64 -> "dec.readSfixed64()"
        Type.TYPE_DOUBLE -> "dec.readFloat64()"
        Type.TYPE_STRING -> "dec.readString()"
        Type.TYPE_BYTES -> "dec.readBytes()"
        else -> throw PluginValidationException("omnibuf: unsupported read scalar type $type")
    }

    private fun emitReadElementExpr(type: Type): String = when (type) {
        Type.TYPE_BOOL -> "dec.readContainerBool()"
        else -> emitReadSingularExpr(type)
    }

    private fun emitOpaqueScalarRead(type: Type, fnum: Int, defaultExpr: String): String = when (type) {
        Type.TYPE_UINT32 -> "OpaqueReader.readUint32(buffer, offset, length, $fnum, $defaultExpr)"
        Type.TYPE_UINT64 -> "OpaqueReader.readUint64(buffer, offset, length, $fnum, $defaultExpr)"
        Type.TYPE_INT32, Type.TYPE_SINT32, Type.TYPE_ENUM -> "OpaqueReader.readSint32(buffer, offset, length, $fnum, $defaultExpr)"
        Type.TYPE_INT64, Type.TYPE_SINT64 -> "OpaqueReader.readSint64(buffer, offset, length, $fnum, $defaultExpr)"
        Type.TYPE_BOOL -> "OpaqueReader.readBool(buffer, offset, length, $fnum, $defaultExpr)"
        Type.TYPE_FIXED32 -> "OpaqueReader.readFixed32(buffer, offset, length, $fnum, $defaultExpr)"
        Type.TYPE_SFIXED32 -> "OpaqueReader.readSfixed32(buffer, offset, length, $fnum, $defaultExpr)"
        Type.TYPE_FLOAT -> "OpaqueReader.readFloat32(buffer, offset, length, $fnum, $defaultExpr)"
        Type.TYPE_FIXED64 -> "OpaqueReader.readFixed64(buffer, offset, length, $fnum, $defaultExpr)"
        Type.TYPE_SFIXED64 -> "OpaqueReader.readSfixed64(buffer, offset, length, $fnum, $defaultExpr)"
        Type.TYPE_DOUBLE -> "OpaqueReader.readFloat64(buffer, offset, length, $fnum, $defaultExpr)"
        Type.TYPE_STRING -> "OpaqueReader.readString(buffer, offset, length, $fnum, $defaultExpr)"
        Type.TYPE_BYTES -> "OpaqueReader.readBytes(buffer, offset, length, $fnum, $defaultExpr)"
        else -> throw PluginValidationException("omnibuf: unsupported opaque read scalar type $type")
    }

    private fun toPascalCase(snake: String): String {
        val sb = StringBuilder(snake.length)
        var upper = true
        for (c in snake) {
            if (c == '_') {
                upper = true
            } else if (upper) {
                sb.append(c.uppercaseChar())
                upper = false
            } else {
                sb.append(c)
            }
        }
        return sb.toString()
    }

    private fun toCamelCase(snake: String): String {
        val p = toPascalCase(snake)
        if (p.isEmpty()) return p
        return p[0].lowercaseChar() + p.substring(1)
    }

    private fun safeCamelName(name: String): String =
        if (KOTLIN_RESERVED.contains(name)) "${name}_" else name

    private fun ktStringLiteral(s: String): String {
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (c in s) {
            when (c) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '$' -> sb.append("\\$")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (c.code < 0x20 || c.code == 0x7F) {
                        sb.append("\\u").append(c.code.toString(16).padStart(4, '0'))
                    } else {
                        sb.append(c)
                    }
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }
}
