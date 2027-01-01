package com.omnibuf.plugin

import com.google.protobuf.DescriptorProtos.DescriptorProto
import com.google.protobuf.DescriptorProtos.Edition
import com.google.protobuf.DescriptorProtos.FeatureSet
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto
import com.google.protobuf.DescriptorProtos.FieldOptions
import com.google.protobuf.DescriptorProtos.FileDescriptorProto
import com.google.protobuf.compiler.PluginProtos.CodeGeneratorRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ProtocGenOmniBufKtTest {

    @Test
    fun generatesPureKmpKotlinForEditions2023WithDefaults() {
        val msg = DescriptorProto.newBuilder()
            .setName("Sensor")
            .addField(
                FieldDescriptorProto.newBuilder()
                    .setName("temp")
                    .setNumber(1)
                    .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)
                    .setType(FieldDescriptorProto.Type.TYPE_DOUBLE)
                    .setDefaultValue("-0.0")
            )
            .addField(
                FieldDescriptorProto.newBuilder()
                    .setName("label")
                    .setNumber(2)
                    .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)
                    .setType(FieldDescriptorProto.Type.TYPE_STRING)
                    .setDefaultValue("rack-1")
            )
            .build()

        val file = FileDescriptorProto.newBuilder()
            .setName("sensor.proto")
            .setPackage("demo")
            .setSyntax("editions")
            .setEdition(Edition.EDITION_2023)
            .addMessageType(msg)
            .build()

        val req = CodeGeneratorRequest.newBuilder()
            .addFileToGenerate("sensor.proto")
            .addProtoFile(file)
            .build()

        val resp = ProtocGenOmniBufKt.generate(req)
        assertEquals("", resp.error)
        assertEquals(1, resp.fileCount)
        val generated = resp.getFile(0).content
        assertTrue(generated.contains("class OmniBufSensor"))
        assertTrue(generated.contains("class OpaqueSensor"))
        assertTrue(generated.contains("-0.0"))
        assertTrue(generated.contains("\"rack-1\""))
        assertTrue(!generated.contains("import java."))
    }

    @Test
    fun rejectsEditionsLegacyRequiredAndUtf8None() {
        val reqField = FieldDescriptorProto.newBuilder()
            .setName("req_str")
            .setNumber(1)
            .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)
            .setType(FieldDescriptorProto.Type.TYPE_STRING)
            .setOptions(
                FieldOptions.newBuilder()
                    .setFeatures(FeatureSet.newBuilder().setFieldPresence(FeatureSet.FieldPresence.LEGACY_REQUIRED))
            )
            .build()

        val file = FileDescriptorProto.newBuilder()
            .setName("bad.proto")
            .setPackage("demo")
            .setSyntax("editions")
            .setEdition(Edition.EDITION_2023)
            .addMessageType(DescriptorProto.newBuilder().setName("Bad").addField(reqField))
            .build()

        val resp = ProtocGenOmniBufKt.generate(
            CodeGeneratorRequest.newBuilder().addFileToGenerate("bad.proto").addProtoFile(file).build()
        )
        assertTrue(resp.error.contains("LEGACY_REQUIRED"))

        val utf8NoneField = FieldDescriptorProto.newBuilder()
            .setName("raw_str")
            .setNumber(1)
            .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)
            .setType(FieldDescriptorProto.Type.TYPE_STRING)
            .setOptions(
                FieldOptions.newBuilder()
                    .setFeatures(FeatureSet.newBuilder().setUtf8Validation(FeatureSet.Utf8Validation.NONE))
            )
            .build()
        val file2 = FileDescriptorProto.newBuilder()
            .setName("bad2.proto")
            .setPackage("demo")
            .setSyntax("editions")
            .setEdition(Edition.EDITION_2023)
            .addMessageType(DescriptorProto.newBuilder().setName("Bad2").addField(utf8NoneField))
            .build()

        val resp2 = ProtocGenOmniBufKt.generate(
            CodeGeneratorRequest.newBuilder().addFileToGenerate("bad2.proto").addProtoFile(file2).build()
        )
        assertTrue(resp2.error.contains("UTF-8 NONE"))
    }
}
