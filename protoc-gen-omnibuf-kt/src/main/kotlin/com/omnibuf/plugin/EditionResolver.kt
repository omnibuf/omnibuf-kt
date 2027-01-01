package com.omnibuf.plugin

import com.google.protobuf.DescriptorProtos.DescriptorProto
import com.google.protobuf.DescriptorProtos.Edition
import com.google.protobuf.DescriptorProtos.FeatureSet
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto
import com.google.protobuf.DescriptorProtos.FileDescriptorProto
import com.google.protobuf.compiler.PluginProtos.CodeGeneratorResponse

/**
 * Resolves Protobuf Editions (2023, 2024, 2026) features and validates OmniBuf schema constraints.
 */
internal object EditionResolver {
    const val EDITION_PROTO2_VALUE: Int = 998
    const val EDITION_PROTO3_VALUE: Int = 999
    const val MIN_EDITION: Int = 1000 // Edition.EDITION_2023_VALUE
    const val EDITION_2024_VALUE: Int = 1001
    const val MAX_EDITION: Int = 1002 // Edition.EDITION_2026_VALUE

    const val SUPPORTED_FEATURES: Long =
        (CodeGeneratorResponse.Feature.FEATURE_PROTO3_OPTIONAL_VALUE or
            CodeGeneratorResponse.Feature.FEATURE_SUPPORTS_EDITIONS_VALUE).toLong()

    fun isEditions(file: FileDescriptorProto): Boolean = file.syntax == "editions"

    fun extractEditionNumber(file: FileDescriptorProto): Int {
        if (file.hasEdition()) return file.edition.number
        val unknown = file.unknownFields
        if (unknown.hasField(FileDescriptorProto.EDITION_FIELD_NUMBER)) {
            val varints = unknown.getField(FileDescriptorProto.EDITION_FIELD_NUMBER).varintList
            if (varints.isNotEmpty()) return varints[0].toInt()
        }
        return Edition.EDITION_UNKNOWN_VALUE
    }

    fun hasEditionField(file: FileDescriptorProto): Boolean =
        file.hasEdition() || file.unknownFields.hasField(FileDescriptorProto.EDITION_FIELD_NUMBER)

    fun isDescriptorOptionExtension(ext: FieldDescriptorProto): Boolean {
        val extendee = normalizeTypeName(ext.extendee)
        if (!extendee.startsWith(".google.protobuf.") || !extendee.endsWith("Options")) return false
        return extendee.indexOf('.', ".google.protobuf.".length) < 0
    }

    fun defaultEditionFeatures(): FeatureSet =
        FeatureSet.newBuilder()
            .setFieldPresence(FeatureSet.FieldPresence.EXPLICIT)
            .setEnumType(FeatureSet.EnumType.OPEN)
            .setRepeatedFieldEncoding(FeatureSet.RepeatedFieldEncoding.PACKED)
            .setUtf8Validation(FeatureSet.Utf8Validation.VERIFY)
            .setMessageEncoding(FeatureSet.MessageEncoding.LENGTH_PREFIXED)
            .setJsonFormat(FeatureSet.JsonFormat.ALLOW)
            .build()

    fun validateFileSyntaxAndEdition(source: FileDescriptorProto) {
        if (isEditions(source)) {
            val edition = extractEditionNumber(source)
            if (edition != MIN_EDITION && edition != EDITION_2024_VALUE && edition != MAX_EDITION) {
                throw IllegalArgumentException(
                    "omnibuf: unsupported protobuf edition $edition in ${source.name}"
                )
            }
            return
        }
        val syntax = source.syntax
        if (syntax.isNotEmpty() && syntax != "proto2" && syntax != "proto3") {
            throw IllegalArgumentException(
                "omnibuf: unsupported protobuf edition/syntax \"$syntax\" in ${source.name}"
            )
        }
        if (hasEditionField(source)) {
            val edition = extractEditionNumber(source)
            if (edition != EDITION_PROTO2_VALUE && edition != EDITION_PROTO3_VALUE) {
                throw IllegalArgumentException(
                    "omnibuf: unsupported protobuf edition $edition in ${source.name}"
                )
            }
        }
    }

    fun resolve(source: FileDescriptorProto): FileDescriptorProto {
        validateFileSyntaxAndEdition(source)
        if (!isEditions(source)) return source

        for (ext in source.extensionList) {
            if (!isDescriptorOptionExtension(ext)) {
                throw IllegalArgumentException(
                    "omnibuf: editions extensions are not supported in ${source.name} (${ext.name} extends ${ext.extendee})"
                )
            }
        }

        val base = defaultEditionFeatures().toBuilder()
            .mergeFrom(source.options.features)
            .build()
        val file = source.toBuilder().setSyntax("proto3")
        for (i in 0 until source.messageTypeCount) {
            file.setMessageType(i, resolveMessage(source.getMessageType(i), base))
        }
        return file.build()
    }

    private fun resolveMessage(source: DescriptorProto, parent: FeatureSet): DescriptorProto {
        if (source.extensionRangeCount > 0) {
            throw IllegalArgumentException(
                "omnibuf: editions extension ranges are not supported on message ${source.name}"
            )
        }
        for (ext in source.extensionList) {
            if (!isDescriptorOptionExtension(ext)) {
                throw IllegalArgumentException(
                    "omnibuf: editions extensions are not supported on message ${source.name} (${ext.name} extends ${ext.extendee})"
                )
            }
        }

        val features = parent.toBuilder().mergeFrom(source.options.features).build()
        val msg = source.toBuilder()
        val mapFieldFeaturesByEntry = HashMap<String, FeatureSet>()

        for (i in 0 until source.fieldCount) {
            val field = source.getField(i)
            val resolvedBuilder = features.toBuilder()
            if (field.hasOneofIndex() && field.oneofIndex >= 0 && field.oneofIndex < source.oneofDeclCount) {
                resolvedBuilder.mergeFrom(source.getOneofDecl(field.oneofIndex).options.features)
            }
            val resolved = resolvedBuilder.mergeFrom(field.options.features).build()

            if (field.label == FieldDescriptorProto.Label.LABEL_REQUIRED ||
                (resolved.fieldPresence != FeatureSet.FieldPresence.EXPLICIT &&
                    resolved.fieldPresence != FeatureSet.FieldPresence.IMPLICIT)
            ) {
                throw IllegalArgumentException(
                    "omnibuf: editions LEGACY_REQUIRED is not supported (${field.name})"
                )
            }
            if (field.type == FieldDescriptorProto.Type.TYPE_STRING &&
                resolved.utf8Validation != FeatureSet.Utf8Validation.VERIFY
            ) {
                throw IllegalArgumentException(
                    "omnibuf: editions UTF-8 NONE is not supported (${field.name})"
                )
            }

            if (field.label == FieldDescriptorProto.Label.LABEL_REPEATED &&
                (field.type == FieldDescriptorProto.Type.TYPE_MESSAGE || field.type == FieldDescriptorProto.Type.TYPE_GROUP) &&
                field.options.hasFeatures()
            ) {
                val entrySimple = simpleTypeName(field.typeName)
                if (entrySimple.isNotEmpty()) {
                    mapFieldFeaturesByEntry[entrySimple] = field.options.features
                }
            }

            val f = field.toBuilder()
            if (field.type == FieldDescriptorProto.Type.TYPE_GROUP) {
                f.type = FieldDescriptorProto.Type.TYPE_MESSAGE
            }
            if (!field.hasOneofIndex() &&
                field.label != FieldDescriptorProto.Label.LABEL_REPEATED &&
                !source.options.mapEntry &&
                f.type != FieldDescriptorProto.Type.TYPE_MESSAGE
            ) {
                f.proto3Optional = resolved.fieldPresence == FeatureSet.FieldPresence.EXPLICIT
            }
            msg.setField(i, f)
        }

        for (i in 0 until source.nestedTypeCount) {
            val nested = source.getNestedType(i)
            val nestedParent = if (nested.options.mapEntry) {
                val mapFeatures = mapFieldFeaturesByEntry[nested.name]
                if (mapFeatures != null) features.toBuilder().mergeFrom(mapFeatures).build() else features
            } else {
                features
            }
            msg.setNestedType(i, resolveMessage(nested, nestedParent))
        }
        return msg.build()
    }

    fun normalizeTypeName(typeName: String?): String {
        if (typeName.isNullOrEmpty()) return ""
        return if (typeName.startsWith(".")) typeName else ".$typeName"
    }

    private fun simpleTypeName(typeName: String?): String {
        if (typeName.isNullOrEmpty()) return ""
        val dot = typeName.lastIndexOf('.')
        return if (dot >= 0) typeName.substring(dot + 1) else typeName
    }
}
