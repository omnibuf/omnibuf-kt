package com.omnibuf.conformance

import com.omnibuf.serialization.OmniBufField
import com.omnibuf.serialization.OmniBufMessage
import com.omnibuf.serialization.WireKind
import kotlinx.serialization.Serializable

/**
 * `@Serializable` Kotlin data classes for `TIER_ANNOTATED_STRUCT` conformance and framing.
 */
object ConformanceModels {

    @Serializable
    @OmniBufMessage(name = "ConformanceRequest")
    data class ConformanceRequestFrame(
        @OmniBufField(id = 1, name = "test_name") val testName: String = "",
        @OmniBufField(id = 2, name = "message_type") val messageType: String = "",
        @OmniBufField(id = 3, wire = WireKind.UINT, name = "tier") val tier: UInt = 0u,
        @OmniBufField(id = 4, wire = WireKind.UINT, name = "requested_output_format") val requestedOutputFormat: UInt = 0u,
        @OmniBufField(id = 5, name = "omnibuf_payload") val omnibufPayload: ByteArray = ByteArray(0),
        @OmniBufField(id = 6, name = "json_payload") val jsonPayload: String = "",
        @OmniBufField(id = 7, name = "self_describing") val selfDescribing: Boolean = false,
        @OmniBufField(id = 8, name = "test_opaque_splice") val testOpaqueSplice: Boolean = false,
        @OmniBufField(id = 9, name = "test_opaque_splice_shrink") val testOpaqueSpliceShrink: Boolean = false,
    )

    @Serializable
    @OmniBufMessage(name = "ConformanceResponse")
    data class ConformanceResponseFrame(
        @OmniBufField(id = 1, name = "parse_error") val parseError: String = "",
        @OmniBufField(id = 2, name = "serialize_error") val serializeError: String = "",
        @OmniBufField(id = 3, name = "runtime_error") val runtimeError: String = "",
        @OmniBufField(id = 4, name = "skipped") val skipped: String = "",
        @OmniBufField(id = 5, name = "omnibuf_payload") val omnibufPayload: ByteArray = ByteArray(0),
        @OmniBufField(id = 6, name = "json_payload") val jsonPayload: String = "",
    )

    @Serializable
    @OmniBufMessage(name = "Location")
    data class AnnotatedLocation(
        @OmniBufField(id = 1, name = "region") val region: String = "",
        @OmniBufField(id = 2, name = "datacenter") val datacenter: String = "",
        @OmniBufField(id = 3, name = "city") val city: String = "",
        @OmniBufField(id = 4, name = "rack") val rack: UInt = 0u,
        @OmniBufField(id = 5, name = "latitude") val latitude: Float = 0.0f,
        @OmniBufField(id = 6, name = "longitude") val longitude: Float = 0.0f,
    )

    @Serializable
    @OmniBufMessage(name = "Neighbor")
    data class AnnotatedNeighbor(
        @OmniBufField(id = 1, name = "peer_asn") val peerAsn: UInt = 0u,
        @OmniBufField(id = 2, name = "router") val router: String = "",
        @OmniBufField(id = 3, name = "latency_us") val latencyUs: UInt = 0u,
        @OmniBufField(id = 4, name = "established") val established: Boolean = false,
    )

    @Serializable
    @OmniBufMessage(name = "PeerUpdate")
    data class AnnotatedPeerUpdate(
        @OmniBufField(id = 1, name = "asn") val asn: UInt = 0u,
        @OmniBufField(id = 2, name = "router_id") val routerId: String = "",
        @OmniBufField(id = 3, name = "active") val active: Boolean = false,
        @OmniBufField(id = 4, name = "uptime_sec") val uptimeSec: ULong = 0uL,
        @OmniBufField(id = 5, wire = WireKind.SINT, name = "rssi_dbm") val rssiDbm: Int = 0,
        @OmniBufField(id = 6, name = "cpu_load") val cpuLoad: Double = 0.0,
        @OmniBufField(id = 7, name = "tags") val tags: List<String> = emptyList(),
        @OmniBufField(id = 8, name = "prefixes") val prefixes: List<UInt> = emptyList(),
        @OmniBufField(id = 9, name = "location") val location: AnnotatedLocation? = null,
        @OmniBufField(id = 10, name = "neighbors") val neighbors: List<AnnotatedNeighbor> = emptyList(),
        @OmniBufField(id = 11, name = "sequence") val sequence: ULong = 0uL,
    )

    @Serializable
    @OmniBufMessage(name = "AllTypesSubMsg")
    data class AnnotatedAllTypesSubMsg(
        @OmniBufField(id = 1, name = "id") val id: UInt = 0u,
        @OmniBufField(id = 2, name = "label") val label: String = "",
        @OmniBufField(id = 3, name = "flag") val flag: Boolean = false,
        @OmniBufField(id = 4, wire = WireKind.SINT, name = "score") val score: Long = 0L,
    )

    @Serializable
    @OmniBufMessage(name = "TestAllTypes")
    data class AnnotatedTestAllTypes(
        @OmniBufField(id = 1, name = "f1_uint32") val f1Uint32: UInt = 0u,
        @OmniBufField(id = 2, name = "f2_uint64") val f2Uint64: ULong = 0uL,
        @OmniBufField(id = 3, wire = WireKind.SINT, name = "f3_sint32") val f3Sint32: Int = 0,
        @OmniBufField(id = 4, wire = WireKind.SINT, name = "f4_sint64") val f4Sint64: Long = 0L,
        @OmniBufField(id = 5, name = "f5_bool") val f5Bool: Boolean = false,
        @OmniBufField(id = 6, name = "f6_string") val f6String: String = "",
        @OmniBufField(id = 7, name = "f7_bytes") val f7Bytes: ByteArray = ByteArray(0),
        @OmniBufField(id = 8, name = "f8_sub_msg") val f8SubMsg: AnnotatedAllTypesSubMsg? = null,
        @OmniBufField(id = 9, name = "f9_string_arr") val f9StringArr: List<String> = emptyList(),
        @OmniBufField(id = 10, name = "f10_uint32_arr") val f10Uint32Arr: List<UInt> = emptyList(),
        @OmniBufField(id = 11, name = "f11_sub_msg_arr") val f11SubMsgArr: List<AnnotatedAllTypesSubMsg> = emptyList(),
        @OmniBufField(id = 12, name = "f12_map_str_uint") val f12MapStrUint: Map<String, ULong> = emptyMap(),
        @OmniBufField(id = 13, name = "f13_float32") val f13Float32: Float = 0.0f,
        @OmniBufField(id = 14, name = "f14_float64") val f14Float64: Double = 0.0,
        @OmniBufField(id = 15, wire = WireKind.FIXED32, name = "f15_fixed32") val f15Fixed32: UInt = 0u,
        @OmniBufField(id = 16, wire = WireKind.FIXED64, name = "f16_fixed64") val f16Fixed64: ULong = 0uL,
        @OmniBufField(id = 20, name = "f20_overflow_str") val f20OverflowStr: String = "",
    )

    @Serializable
    @OmniBufMessage(name = "TreeNode")
    data class TreeNode(
        @OmniBufField(id = 1, name = "id") val id: UInt = 0u,
        @OmniBufField(id = 2, name = "name") val name: String = "",
        @OmniBufField(id = 3, wire = WireKind.SINT, name = "weight") val weight: Long = 0L,
        @OmniBufField(id = 4, name = "primary") val primary: TreeNode? = null,
        @OmniBufField(id = 5, name = "children") val children: List<TreeNode>? = emptyList(),
        @OmniBufField(id = 6, name = "branches") val branches: List<TreeNode>? = emptyList(),
        @OmniBufField(id = 7, name = "labels") val labels: Map<String, ULong>? = emptyMap(),
    )

    @Serializable
    @OmniBufMessage(name = "NestedNIC")
    data class NestedNIC(
        @OmniBufField(id = 1, name = "if_index") val ifIndex: UInt = 0u,
        @OmniBufField(id = 2, name = "mac") val mac: String = "",
        @OmniBufField(id = 3, name = "ips") val ips: List<UInt> = emptyList(),
    )

    @Serializable
    @OmniBufMessage(name = "NestedServer")
    data class NestedServer(
        @OmniBufField(id = 1, name = "server_id") val serverId: UInt = 0u,
        @OmniBufField(id = 2, name = "hostname") val hostname: String = "",
        @OmniBufField(id = 3, name = "nics") val nics: List<NestedNIC> = emptyList(),
    )

    @Serializable
    @OmniBufMessage(name = "NestedRack")
    data class NestedRack(
        @OmniBufField(id = 1, name = "rack_id") val rackId: UInt = 0u,
        @OmniBufField(id = 2, name = "zone") val zone: String = "",
        @OmniBufField(id = 3, name = "servers") val servers: List<NestedServer> = emptyList(),
    )

    @Serializable
    @OmniBufMessage(name = "NestedCluster")
    data class NestedCluster(
        @OmniBufField(id = 1, name = "cluster_name") val clusterName: String = "",
        @OmniBufField(id = 2, name = "racks") val racks: List<NestedRack> = emptyList(),
        @OmniBufField(id = 3, name = "epoch") val epoch: ULong = 0uL,
    )
}
