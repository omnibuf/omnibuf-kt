package com.omnibuf.protobuf

import com.google.protobuf.DescriptorProtos.DescriptorProto
import com.google.protobuf.DescriptorProtos.Edition
import com.google.protobuf.DescriptorProtos.EnumDescriptorProto
import com.google.protobuf.DescriptorProtos.EnumOptions
import com.google.protobuf.DescriptorProtos.EnumValueDescriptorProto
import com.google.protobuf.DescriptorProtos.FeatureSet
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto
import com.google.protobuf.DescriptorProtos.FileDescriptorProto
import com.google.protobuf.Descriptors.FileDescriptor
import com.google.protobuf.DynamicMessage
import com.omnibuf.MarshalOptions
import com.omnibuf.SchemaMeta
import com.omnibuf.WireEncoder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull

class OmniBufProtobufTest {

    @Test
    fun dynamicMessageRoundTripAndField0() {
        val fileProto = FileDescriptorProto.newBuilder()
            .setName("dyn.proto")
            .setPackage("dyn")
            .setSyntax("proto3")
            .addMessageType(
                DescriptorProto.newBuilder()
                    .setName("Node")
                    .addField(
                        FieldDescriptorProto.newBuilder()
                            .setName("id")
                            .setNumber(1)
                            .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)
                            .setType(FieldDescriptorProto.Type.TYPE_UINT32)
                    )
                    .addField(
                        FieldDescriptorProto.newBuilder()
                            .setName("name")
                            .setNumber(2)
                            .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)
                            .setType(FieldDescriptorProto.Type.TYPE_STRING)
                    )
                    .addField(
                        FieldDescriptorProto.newBuilder()
                            .setName("score")
                            .setNumber(3)
                            .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)
                            .setType(FieldDescriptorProto.Type.TYPE_SINT64)
                    )
            )
            .build()

        val fd = FileDescriptor.buildFrom(fileProto, emptyArray())
        val md = fd.findMessageTypeByName("Node")
        val msg = DynamicMessage.newBuilder(md)
            .setField(md.findFieldByName("id"), 42)
            .setField(md.findFieldByName("name"), "fra-01")
            .setField(md.findFieldByName("score"), -99L)
            .build()

        val bytes = OmniBufProtobuf.marshal(msg, MarshalOptions.DETERMINISTIC_SELF_DESCRIBING)
        val meta = SchemaMeta.readField0(bytes)
        assertNotNull(meta)
        assertEquals("Node", meta.typeName)
        assertEquals("name", meta.fields[2])

        val decoded = OmniBufProtobuf.unmarshal(bytes, DynamicMessage.getDefaultInstance(md))
        assertEquals(42, decoded.getField(md.findFieldByName("id")))
        assertEquals("fra-01", decoded.getField(md.findFieldByName("name")))
        assertEquals(-99L, decoded.getField(md.findFieldByName("score")))
    }

    @Test
    fun tier2ClosedEnumSkipsUnknownValuesCleanly() {
        val statusEnum = EnumDescriptorProto.newBuilder()
            .setName("ClosedStatus")
            .setOptions(
                EnumOptions.newBuilder()
                    .setFeatures(FeatureSet.newBuilder().setEnumType(FeatureSet.EnumType.CLOSED))
            )
            .addValue(EnumValueDescriptorProto.newBuilder().setName("STATUS_OK").setNumber(1))
            .addValue(EnumValueDescriptorProto.newBuilder().setName("STATUS_ERR").setNumber(2))
            .build()

        val msgProto = DescriptorProto.newBuilder()
            .setName("ClosedHolder")
            .addField(
                FieldDescriptorProto.newBuilder()
                    .setName("status")
                    .setNumber(1)
                    .setLabel(FieldDescriptorProto.Label.LABEL_OPTIONAL)
                    .setType(FieldDescriptorProto.Type.TYPE_ENUM)
                    .setTypeName(".ed.ClosedStatus")
            )
            .build()

        val fileProto = FileDescriptorProto.newBuilder()
            .setName("closed.proto")
            .setPackage("ed")
            .setSyntax("editions")
            .setEdition(Edition.EDITION_2023)
            .addEnumType(statusEnum)
            .addMessageType(msgProto)
            .build()

        val fd = FileDescriptor.buildFrom(fileProto, emptyArray())
        val md = fd.findMessageTypeByName("ClosedHolder")
        val statusField = md.findFieldByName("status")

        val enc = WireEncoder()
        enc.writeSint32(1, 999) // unknown closed enum value
        val bytes = enc.toByteArray()

        val builder = DynamicMessage.newBuilder(md)
            .setField(statusField, statusField.enumType.findValueByNumber(2))
        OmniBufProtobuf.unmarshal(bytes, builder)
        assertFalse(builder.hasField(statusField))
    }
}
