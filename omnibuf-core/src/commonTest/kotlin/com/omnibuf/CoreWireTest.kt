package com.omnibuf

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CoreWireTest {

    @Test
    fun prefixVarintRoundTripAndWidths() {
        val values = listOf(
            0L to 1,
            1L to 1,
            127L to 1,
            128L to 2,
            300L to 2,
            16_383L to 2,
            16_384L to 4,
            536_870_911L to 4,
            536_870_912L to 9,
            Long.MAX_VALUE to 9,
            -1L to 9, // 0xFFFF_FFFF_FFFF_FFFF unsigned
        )
        val buf = ByteArray(16)
        for ((v, expectedLen) in values) {
            assertEquals(expectedLen, PrefixVarint.encodedLength(v))
            val end = PrefixVarint.write(buf, 0, v)
            assertEquals(expectedLen, end)
            assertEquals(expectedLen, PrefixVarint.widthFromLeadingByte(buf[0].toInt()))
            val dec = PrefixVarint.decode(buf, 0, end)
            assertEquals(v, dec.value)
            assertEquals(expectedLen, dec.bytesRead)
        }
    }

    @Test
    fun prefixVarintRejectsReservedMarkersAndAcceptsNonMinimal() {
        for (b in listOf(0x08, 0x10, 0x18, 0x20, 0xF8)) {
            assertFailsWith<OmniBufException> {
                PrefixVarint.decode(byteArrayOf(b.toByte()), 0, 1)
            }
        }
        // Non-minimal 2-byte encoding of 42: (42 << 2) | 2 = 0xAA 0x00
        val nonMin = byteArrayOf(0xAA.toByte(), 0x00)
        val dec = PrefixVarint.decode(nonMin, 0, 2)
        assertEquals(42L, dec.value)
        assertEquals(2, dec.bytesRead)
    }

    @Test
    fun zigZagRoundTrip() {
        val cases = listOf(0L to 0L, -1L to 1L, 1L to 2L, -64L to 127L, 64L to 128L, Long.MIN_VALUE to -1L)
        for ((signed, expectedU) in cases) {
            val encoded = PrefixVarint.encodeZigZag64(signed)
            assertEquals(expectedU, encoded)
            assertEquals(signed, PrefixVarint.decodeZigZag64(encoded))
        }
    }

    @Test
    fun strictUtf8ValidationAndOrdering() {
        assertTrue(Utf8Codec.isValidUtf8("hello 🌍 世界".encodeToByteArray()))
        assertFalse(Utf8Codec.isValidUtf8(byteArrayOf(0xC0.toByte(), 0xAF.toByte()))) // overlong
        assertFalse(Utf8Codec.isValidUtf8(byteArrayOf(0xED.toByte(), 0xA0.toByte(), 0x80.toByte()))) // surrogate
        assertFalse(Utf8Codec.isValidUtf8(byteArrayOf(0xF4.toByte(), 0x90.toByte(), 0x80.toByte(), 0x80.toByte()))) // > U+10FFFF
        // U+E000 vs U+10000: UTF-8 byte order puts U+E000 before U+10000
        val e000 = "\uE000"
        val supp = "\uD800\uDC00" // U+10000
        assertTrue(Utf8Codec.compareUtf8(e000, supp) < 0)
    }

    @Test
    fun encoderBackpatchingAcross16KiBBoundary() {
        val enc = WireEncoder()
        val largeStr = "a".repeat(20_000)
        val tok = enc.beginSubMsgFast(9)
        enc.writeString(2, largeStr)
        enc.endContainerAt(tok)
        val bytes = enc.toByteArray()

        WireDecoder.validateMessage(bytes)
        val sub = OpaqueReader.readSubMsg(bytes, 0, bytes.size, 9) { b, o, l ->
            OpaqueReader.readString(b, o, l, 2)
        }
        assertEquals(largeStr, sub)
    }

    @Test
    fun opaqueSpliceDeduplicatesStripsAndDetachesAliasedBuffer() {
        val enc = WireEncoder()
        enc.writeUint32(1, 10)
        enc.writeString(2, "old")
        enc.writeUint32(1, 20)
        enc.writeUint64(11, 100L)
        val pkt = enc.toByteArray()

        // Mutate field 1 -> 999, strip field 2, insert field 5 -> -42
        val dirtyMask = (1L shl 1) or (1L shl 2) or (1L shl 5)
        val spliced = OpaqueSplicer.spliceFieldsValidated(pkt, 0, pkt.size, dirtyMask, 11, { e, f ->
            when (f) {
                1 -> e.writeUint32(1, 999)
                2 -> {} // strip
                5 -> e.writeSint32(5, -42)
            }
        })

        assertEquals(999, OpaqueReader.readUint32(spliced, 0, spliced.size, 1))
        assertFalse(OpaqueReader.hasField(spliced, 0, spliced.size, 2, 1 shl WireType.WIRE_STRING))
        assertEquals(-42, OpaqueReader.readSint32(spliced, 0, spliced.size, 5))
        assertEquals(100L, OpaqueReader.readUint64(spliced, 0, spliced.size, 11))

        // Aliased buffer safety
        val storage = ByteArray(16 + pkt.size + 128)
        pkt.copyInto(storage, 16)
        val aliasedTarget = WireEncoder(storage, 16)
        val got = OpaqueSplicer.spliceFields(storage, 16, pkt.size, 1L shl 1, 11, { e, f ->
            e.writeUint32(f, 777)
        }, aliasedTarget)
        assertContentEquals(pkt, storage.copyOfRange(16, 16 + pkt.size))
        assertEquals(777, OpaqueReader.readUint32(got, 16, got.size - 16, 1))
    }

    @Test
    fun schemaMetaMergeAndDecodeBlindJson() {
        val meta = SchemaMeta(
            typeName = "Sample",
            fields = mapOf(1 to "big_u64", 2 to "neg_zero", 3 to "raw", 4 to "tiny_f32"),
        )
        val enc = WireEncoder()
        meta.writeField0(enc, deterministic = true)
        enc.writeUint(1, -1L) // 18446744073709551615
        enc.writeFloat64(2, -0.0)
        enc.writeBytes(3, byteArrayOf(0x01, 0x02, 0x03, 0x04))
        enc.writeFloat32(4, 1e-5f)
        val pkt = enc.toByteArray()

        val json = DecodeBlind.decodeBlindJson(pkt)
        assertEquals(
            """{"big_u64":18446744073709551615,"neg_zero":-0,"raw":"AQIDBA==","tiny_f32":0.00001}""",
            json,
        )
    }

    private fun WireEncoder.writeUint64(f: Int, v: Long) = writeUint(f, v)
}
