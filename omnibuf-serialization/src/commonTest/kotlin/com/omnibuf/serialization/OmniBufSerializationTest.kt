package com.omnibuf.serialization

import com.omnibuf.DecodeBlind
import com.omnibuf.MarshalOptions
import com.omnibuf.OmniBufException
import com.omnibuf.SchemaMeta
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

@Serializable
@OmniBufMessage(name = "DepthTreeNode")
data class DepthTreeNode(
    @OmniBufField(id = 1, name = "id") val id: UInt = 0u,
    @OmniBufField(id = 4, name = "primary") val primary: DepthTreeNode? = null,
    @OmniBufField(id = 5, name = "children") val children: List<DepthTreeNode>? = emptyList(),
    @OmniBufField(id = 6, name = "branches") val branches: List<DepthTreeNode>? = emptyList(),
    @OmniBufField(id = 7, name = "labels") val labels: Map<String, ULong>? = emptyMap(),
)

@Serializable
@OmniBufMessage(name = "SampleChild")
data class SampleChild(
    @OmniBufField(id = 1, name = "city") val city: String = "",
    @OmniBufField(id = 2, name = "rack") val rack: UInt = 0u,
)

@Serializable
@OmniBufMessage(name = "SampleMsg")
data class SampleMsg(
    @OmniBufField(id = 1, name = "asn") val asn: UInt = 0u,
    @OmniBufField(id = 2, name = "router") val router: String = "",
    @OmniBufField(id = 3, name = "rssi", wire = WireKind.SINT) val rssi: Int = 0,
    @OmniBufField(id = 4, name = "ratio") val ratio: Double = 0.0,
    @OmniBufField(id = 5, name = "tags") val tags: List<String> = emptyList(),
    @OmniBufField(id = 6, name = "labels") val labels: Map<String, ULong> = emptyMap(),
    @OmniBufField(id = 7, name = "child") val child: SampleChild? = null,
    @OmniBufField(id = 8, name = "raw") val raw: ByteArray = ByteArray(0),
)

class OmniBufSerializationTest {

    @Test
    fun roundTripAndField0AndNegativeZero() {
        val original = SampleMsg(
            asn = 64512u,
            router = "edge-fra01",
            rssi = -62,
            ratio = -0.0,
            tags = listOf("a", "b"),
            labels = mapOf("z" to 2UL, "a" to 1UL),
            child = SampleChild(city = "Frankfurt", rack = 42u),
            raw = byteArrayOf(0xDE.toByte(), 0xAD.toByte()),
        )

        val bytes = OmniBuf.DeterministicSelfDescribing.encodeToByteArray(original)
        val meta = SchemaMeta.readField0(bytes)
        assertNotNull(meta)
        assertEquals("SampleMsg", meta.typeName)
        assertEquals("router", meta.fields[2])
        assertEquals("city", meta.children[7]?.fields?.get(1))

        val decoded = OmniBuf.decodeFromByteArray<SampleMsg>(bytes)
        assertEquals(original.asn, decoded.asn)
        assertEquals(original.router, decoded.router)
        assertEquals(original.rssi, decoded.rssi)
        assertEquals((-0.0).toRawBits(), decoded.ratio.toRawBits())
        assertEquals(original.tags, decoded.tags)
        assertEquals(original.labels, decoded.labels)
        assertEquals(original.child, decoded.child)
        assertContentEquals(original.raw, decoded.raw)

        val json = DecodeBlind.decodeBlindJson(bytes)
        assertEquals(true, json.contains("\"router\":\"edge-fra01\""))
        assertEquals(true, json.contains("\"ratio\":-0"))
    }

    @Test
    fun concatenationMergesArraysMapsAndSubmessages() {
        val p1 = OmniBuf.encodeToByteArray(
            SampleMsg(
                asn = 1u,
                tags = listOf("t1"),
                labels = mapOf("k1" to 10UL, "k2" to 20UL),
                child = SampleChild(city = "FRA"),
            )
        )
        val p2 = OmniBuf.encodeToByteArray(
            SampleMsg(
                asn = 2u,
                tags = listOf("t2", "t3"),
                labels = mapOf("k2" to 99UL, "k3" to 30UL),
                child = SampleChild(rack = 7u),
            )
        )
        val combined = p1 + p2
        val decoded = OmniBuf.decodeFromByteArray<SampleMsg>(combined)
        assertEquals(2u, decoded.asn)
        assertEquals(listOf("t1", "t2", "t3"), decoded.tags)
        assertEquals(mapOf("k1" to 10UL, "k2" to 99UL, "k3" to 30UL), decoded.labels)
        assertEquals(SampleChild(city = "FRA", rack = 7u), decoded.child)
    }

    @Test
    fun treeNodeDepth32DecodesButReencodeThrowsMaxDepth() {
        // Crucible regression 0496b18c0f86ef0b: 32 nested primary submessages (leaf id=1 at depth 32).
        val hex = "9981997d997999759971996d996999659961995d995999559951994d99499945" +
            "9941993d993999359931992d992999259921991d991999159911990d990999052103"
        val depth32 = ByteArray(hex.length / 2) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }

        val decoded32 = OmniBuf.Deterministic.decodeFromByteArray<DepthTreeNode>(depth32)
        assertFailsWith<OmniBufException> {
            OmniBuf.Deterministic.encodeToByteArray(decoded32)
        }

        // Depth 31 (64 bytes): both decode and re-encode succeed cleanly.
        val depth31 = depth32.copyOfRange(2, depth32.size)
        val decoded31 = OmniBuf.Deterministic.decodeFromByteArray<DepthTreeNode>(depth31)
        val reencoded31 = OmniBuf.Deterministic.encodeToByteArray(decoded31)
        assertEquals(true, DecodeBlind.decodeBlindJson(reencoded31).isNotEmpty())
    }
}
