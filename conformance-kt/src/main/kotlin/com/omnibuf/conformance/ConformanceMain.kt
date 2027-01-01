package com.omnibuf.conformance

import com.google.protobuf.ByteString
import com.omnibuf.DecodeBlind
import com.omnibuf.MarshalOptions
import com.omnibuf.NonFiniteFloatException
import com.omnibuf.OmniBufException
import com.omnibuf.OpaqueSplicer
import com.omnibuf.PrefixVarint
import com.omnibuf.WireEncoder
import com.omnibuf.conformance.ConformanceModels.AnnotatedPeerUpdate
import com.omnibuf.conformance.ConformanceModels.AnnotatedTestAllTypes
import com.omnibuf.conformance.ConformanceModels.ConformanceRequestFrame
import com.omnibuf.conformance.ConformanceModels.ConformanceResponseFrame
import com.omnibuf.conformance.ConformanceModels.NestedCluster
import com.omnibuf.conformance.ConformanceModels.TreeNode
import com.omnibuf.pb.bench.Location
import com.omnibuf.pb.bench.Neighbor
import com.omnibuf.pb.bench.OmniBufLocation
import com.omnibuf.pb.bench.OmniBufNeighbor
import com.omnibuf.pb.bench.OmniBufPeerUpdate
import com.omnibuf.pb.bench.OpaquePeerUpdate
import com.omnibuf.pb.bench.PeerUpdate
import com.omnibuf.pb.conformance.AllTypesSubMsg
import com.omnibuf.pb.conformance.Editions2023Child
import com.omnibuf.pb.conformance.Editions2023Status
import com.omnibuf.pb.conformance.Editions2024Child
import com.omnibuf.pb.conformance.Editions2024Status
import com.omnibuf.pb.conformance.Editions2026Child
import com.omnibuf.pb.conformance.Editions2026Status
import com.omnibuf.pb.conformance.OmniBufAllTypesSubMsg
import com.omnibuf.pb.conformance.OmniBufEditions2023Child
import com.omnibuf.pb.conformance.OmniBufEditions2024Child
import com.omnibuf.pb.conformance.OmniBufEditions2026Child
import com.omnibuf.pb.conformance.OmniBufTestAllTypes
import com.omnibuf.pb.conformance.OmniBufTestEditions2023
import com.omnibuf.pb.conformance.OmniBufTestEditions2024
import com.omnibuf.pb.conformance.OmniBufTestEditions2026
import com.omnibuf.pb.conformance.OpaqueEditions2023Child
import com.omnibuf.pb.conformance.OpaqueEditions2024Child
import com.omnibuf.pb.conformance.OpaqueEditions2026Child
import com.omnibuf.pb.conformance.OpaqueTestAllTypes
import com.omnibuf.pb.conformance.OpaqueTestEditions2023
import com.omnibuf.pb.conformance.OpaqueTestEditions2024
import com.omnibuf.pb.conformance.OpaqueTestEditions2026
import com.omnibuf.pb.conformance.TestAllTypes
import com.omnibuf.pb.conformance.TestEditions2023
import com.omnibuf.pb.conformance.TestEditions2024
import com.omnibuf.pb.conformance.TestEditions2026
import com.omnibuf.protobuf.OmniBufProtobuf
import com.omnibuf.serialization.OmniBuf
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/**
 * Cross-language OmniBuf v1 conformance adapter communicating over 4-byte little-endian
 * length-prefixed stdin/stdout frames across all 4 tiers.
 */
object ConformanceMain {
    private const val MAX_FRAME_BYTES = 16 * 1024 * 1024
    private const val WIRE_FORMAT_JSON = 2u
    private const val TIER_PLUGIN = 1u
    private const val TIER_PROTOBUF_TYPES = 2u
    private const val TIER_ANNOTATED_STRUCT = 3u
    private const val TIER_BLIND = 4u

    @JvmStatic
    fun main(args: Array<String>) {
        val input = BufferedInputStream(System.`in`, 65536)
        val output = BufferedOutputStream(System.out, 65536)
        val lenBuf = ByteArray(4)

        while (true) {
            val first = input.read()
            if (first < 0) return
            lenBuf[0] = first.toByte()
            readFully(input, lenBuf, 1, 3)
            val frameLen = PrefixVarint.getIntLE(lenBuf, 0)
            if (frameLen < 0 || frameLen > MAX_FRAME_BYTES) {
                throw IOException("omnibuf: invalid conformance frame length: $frameLen")
            }

            val reqBytes = ByteArray(frameLen)
            readFully(input, reqBytes, 0, frameLen)

            val req = OmniBuf.decodeFromByteArray<ConformanceRequestFrame>(reqBytes)
            val resp = handleRequest(req)
            val respBytes = OmniBuf.encodeToByteArray(resp)

            PrefixVarint.setIntLE(lenBuf, 0, respBytes.size)
            output.write(lenBuf, 0, 4)
            output.write(respBytes)
            output.flush()
        }
    }

    private fun readFully(input: InputStream, dst: ByteArray, off: Int, len: Int) {
        var read = 0
        while (read < len) {
            val n = input.read(dst, off + read, len - read)
            if (n < 0) throw EOFException("omnibuf: truncated conformance frame")
            read += n
        }
    }

    fun handleRequest(req: ConformanceRequestFrame): ConformanceResponseFrame =
        try {
            val payload = req.omnibufPayload
            when (req.tier) {
                TIER_BLIND -> handleBlind(req, payload)
                TIER_PLUGIN -> handlePlugin(req, payload)
                TIER_PROTOBUF_TYPES -> handleProtobufTypes(req, payload)
                TIER_ANNOTATED_STRUCT -> handleAnnotatedStruct(req, payload)
                else -> ConformanceResponseFrame(runtimeError = "unsupported tier: ${req.tier}")
            }
        } catch (t: Throwable) {
            ConformanceResponseFrame(runtimeError = t.message ?: t.toString())
        }

    private fun handleBlind(req: ConformanceRequestFrame, payload: ByteArray): ConformanceResponseFrame {
        if (req.requestedOutputFormat == WIRE_FORMAT_JSON) {
            return try {
                ConformanceResponseFrame(jsonPayload = DecodeBlind.decodeBlindJson(payload))
            } catch (_: NonFiniteFloatException) {
                ConformanceResponseFrame(jsonPayload = "{}")
            } catch (e: OmniBufException) {
                ConformanceResponseFrame(parseError = e.message ?: "parse error")
            }
        }
        return try {
            DecodeBlind.decodeBlind(payload)
            ConformanceResponseFrame()
        } catch (e: OmniBufException) {
            ConformanceResponseFrame(parseError = e.message ?: "parse error")
        }
    }

    // ========================================================================
    // Tier 1: protoc-gen-omnibuf-kt
    // ========================================================================

    private fun handlePlugin(req: ConformanceRequestFrame, payload: ByteArray): ConformanceResponseFrame =
        when (req.messageType) {
            "omnibuf.bench.PeerUpdate" -> handlePluginPeerUpdate(req, payload)
            "omnibuf.conformance.TestAllTypes" -> handlePluginTestAllTypes(req, payload)
            "omnibuf.conformance.TestEditions2023" -> handlePluginEditions2023(req, payload)
            "omnibuf.conformance.TestEditions2024" -> handlePluginEditions2024(req, payload)
            "omnibuf.conformance.TestEditions2026" -> handlePluginEditions2026(req, payload)
            else -> ConformanceResponseFrame(
                skipped = "plugin tier generated for PeerUpdate, TestAllTypes, and Editions 2023/2024/2026"
            )
        }

    private fun handlePluginPeerUpdate(req: ConformanceRequestFrame, payload: ByteArray): ConformanceResponseFrame {
        if (req.testOpaqueSplice || req.testOpaqueSpliceShrink) {
            try {
                val probe = OpaquePeerUpdate(payload)
                probe.setSequence(probe.getSequence() + 1L)
                probe.marshalValidated()
            } catch (e: OmniBufException) {
                return ConformanceResponseFrame(parseError = e.message ?: "parse error")
            }
        }

        val msg = OmniBufPeerUpdate()
            .setAsn(999999)
            .setRouterId("stale-router")
            .setActive(true)
            .setTags(listOf("stale-tag"))
            .setPrefixes(listOf(999))
            .setLocation(OmniBufLocation().setRegion("stale").setCity("stale-city").setRack(999))
            .setNeighbors(listOf(OmniBufNeighbor().setPeerAsn(999).setRouter("stale-neighbor")))
            .setSequence(999999L)

        try {
            OmniBufPeerUpdate.unmarshalInto(payload, msg)
        } catch (e: OmniBufException) {
            return ConformanceResponseFrame(parseError = e.message ?: "parse error")
        }

        if (req.testOpaqueSplice || req.testOpaqueSpliceShrink) {
            checkSpliceAliasedPrefix(payload)
        }

        val op = OpaquePeerUpdate(payload)
        val opLoc = op.getLocation()
        val wantLoc = msg.getLocation()
        val gotCity = opLoc?.getCity() ?: ""
        val wantCity = wantLoc?.getCity() ?: ""
        val gotLat = opLoc?.getLatitude() ?: 0.0f
        val wantLat = wantLoc?.getLatitude() ?: 0.0f
        val gotLon = opLoc?.getLongitude() ?: 0.0f
        val wantLon = wantLoc?.getLongitude() ?: 0.0f

        if (op.getAsn() != msg.getAsn() ||
            op.getRouterId() != msg.getRouterId() ||
            op.getActive() != msg.getActive() ||
            op.getUptimeSec() != msg.getUptimeSec() ||
            op.getRssiDbm() != msg.getRssiDbm() ||
            op.getCpuLoad().toRawBits() != msg.getCpuLoad().toRawBits() ||
            op.getTags().size != msg.getTags().size ||
            op.getPrefixes().size != msg.getPrefixes().size ||
            gotCity != wantCity ||
            gotLat.toRawBits() != wantLat.toRawBits() ||
            gotLon.toRawBits() != wantLon.toRawBits() ||
            op.getNeighbors().size != msg.getNeighbors().size ||
            op.getSequence() != msg.getSequence()
        ) {
            return ConformanceResponseFrame(parseError = "opaque PeerUpdate getter mismatch with decoded struct")
        }

        if (req.testOpaqueSplice) {
            return try {
                op.setAsn(1_000_000)
                op.setRouterId("edge-rtr-fra01-".repeat(20))
                op.setActive(!op.getActive())
                op.setUptimeSec(-1L)
                op.setRssiDbm(-1_000_000)
                op.setCpuLoad(99.875)
                op.setTags(listOf("tag-grow-a", "tag-grow-b", "long-tag-".repeat(20)))
                op.setPrefixes(listOf(100000, 200000, 300000, 400000, 500000, 600000))
                op.setLocation(
                    OmniBufLocation()
                        .setRegion("eu-central-grown")
                        .setDatacenter("fra-dc-".repeat(25))
                        .setCity("Berlin")
                        .setRack(999999)
                        .setLatitude(52.52f)
                        .setLongitude(13.405f)
                )
                op.setSequence(op.getSequence() + 1L)
                ConformanceResponseFrame(omnibufPayload = op.marshalValidated())
            } catch (e: OmniBufException) {
                ConformanceResponseFrame(serializeError = e.message ?: "serialize error")
            }
        }

        if (req.testOpaqueSpliceShrink) {
            return try {
                op.setAsn(1)
                op.setRouterId("r")
                op.setActive(false)
                op.setUptimeSec(5L)
                op.setRssiDbm(-1)
                op.setCpuLoad(0.5)
                op.setTags(listOf("t"))
                op.setPrefixes(listOf(1))
                op.setLocation(
                    OmniBufLocation()
                        .setRegion("r")
                        .setDatacenter("d")
                        .setCity("c")
                        .setRack(1)
                        .setLatitude(1.0f)
                        .setLongitude(2.0f)
                )
                op.setSequence(2L)
                ConformanceResponseFrame(omnibufPayload = op.marshalValidated())
            } catch (e: OmniBufException) {
                ConformanceResponseFrame(serializeError = e.message ?: "serialize error")
            }
        }

        return try {
            ConformanceResponseFrame(
                omnibufPayload = msg.encodeOmniBuf(MarshalOptions.of(deterministic = true, selfDescribing = req.selfDescribing))
            )
        } catch (e: OmniBufException) {
            ConformanceResponseFrame(serializeError = e.message ?: "serialize error")
        }
    }

    private fun handlePluginTestAllTypes(req: ConformanceRequestFrame, payload: ByteArray): ConformanceResponseFrame {
        if (req.testOpaqueSplice || req.testOpaqueSpliceShrink) {
            try {
                val probe = OpaqueTestAllTypes(payload)
                probe.setF1Uint32(probe.getF1Uint32() + 1)
                probe.marshalValidated()
            } catch (e: OmniBufException) {
                return ConformanceResponseFrame(parseError = e.message ?: "parse error")
            }
        }

        val msg = OmniBufTestAllTypes()
            .setF1Uint32(999999)
            .setF5Bool(true)
            .setF6String("stale-str")
            .setF7Bytes(byteArrayOf(0xFF.toByte()))
            .setF8SubMsg(OmniBufAllTypesSubMsg().setId(999).setLabel("stale-sub").setFlag(true).setScore(-999L))
            .setF9StringArr(listOf("stale"))
            .setF10Uint32Arr(listOf(999))
            .setF11SubMsgArr(listOf(OmniBufAllTypesSubMsg().setId(999).setLabel("stale-elem")))
            .setF12MapStrUint(mapOf("stale" to 999L))
            .setF20OverflowStr("stale-overflow")

        try {
            OmniBufTestAllTypes.unmarshalInto(payload, msg)
        } catch (e: OmniBufException) {
            return ConformanceResponseFrame(parseError = e.message ?: "parse error")
        }

        if (req.testOpaqueSplice || req.testOpaqueSpliceShrink) {
            checkSpliceAliasedPrefix(payload)
        }

        val op = OpaqueTestAllTypes(payload)
        op.getF12MapStrUint()
        val opSub = op.getF8SubMsg()
        val wantSub = msg.getF8SubMsg()

        if (op.getF1Uint32() != msg.getF1Uint32() ||
            op.getF2Uint64() != msg.getF2Uint64() ||
            op.getF3Sint32() != msg.getF3Sint32() ||
            op.getF4Sint64() != msg.getF4Sint64() ||
            op.getF5Bool() != msg.getF5Bool() ||
            op.getF6String() != msg.getF6String() ||
            !op.getF7Bytes().contentEquals(msg.getF7Bytes()) ||
            (opSub?.getId() ?: 0) != (wantSub?.getId() ?: 0) ||
            (opSub?.getLabel() ?: "") != (wantSub?.getLabel() ?: "") ||
            (opSub?.getFlag() ?: false) != (wantSub?.getFlag() ?: false) ||
            (opSub?.getScore() ?: 0L) != (wantSub?.getScore() ?: 0L) ||
            op.getF9StringArr().size != msg.getF9StringArr().size ||
            op.getF10Uint32Arr().size != msg.getF10Uint32Arr().size ||
            op.getF11SubMsgArr().size != msg.getF11SubMsgArr().size ||
            op.getF13Float32().toRawBits() != msg.getF13Float32().toRawBits() ||
            op.getF14Float64().toRawBits() != msg.getF14Float64().toRawBits() ||
            op.getF15Fixed32() != msg.getF15Fixed32() ||
            op.getF16Fixed64() != msg.getF16Fixed64() ||
            op.getF20OverflowStr() != msg.getF20OverflowStr()
        ) {
            return ConformanceResponseFrame(parseError = "opaque TestAllTypes getter mismatch with decoded struct")
        }

        if (req.testOpaqueSplice) {
            return try {
                op.setF1Uint32(1_000_000)
                op.setF2Uint64(-1L)
                op.setF3Sint32(-1_000_000)
                op.setF4Sint64(Long.MIN_VALUE)
                op.setF5Bool(!op.getF5Bool())
                op.setF6String("grown-str-".repeat(30))
                val f7 = ByteArray(260) { i -> if (i % 2 == 0) 0xAB.toByte() else 0xCD.toByte() }
                op.setF7Bytes(f7)
                op.setF8SubMsg(
                    OmniBufAllTypesSubMsg()
                        .setId(888888)
                        .setLabel("sub-grown-".repeat(20))
                        .setFlag(true)
                        .setScore(-999999999L)
                )
                op.setF9StringArr(listOf("arr-grow-1", "arr-grow-2", "arr-grow-3-".repeat(15)))
                op.setF10Uint32Arr(listOf(100000, 200000, 300000, 400000, 500000))
                op.setF11SubMsgArr(
                    listOf(
                        OmniBufAllTypesSubMsg().setId(100001).setLabel("elem0-".repeat(25)).setFlag(true).setScore(-500000L),
                        OmniBufAllTypesSubMsg().setId(100002).setLabel("elem1-grown").setFlag(false).setScore(500000L),
                    )
                )
                op.setF12MapStrUint(mapOf("k1" to 1000000L, "k2" to -1L, "k3_long_key" to 424242L))
                op.setF13Float32(-1234.5f)
                op.setF14Float64(3.141592653589793)
                op.setF15Fixed32(0xDEADBEEF.toInt())
                op.setF16Fixed64(0xCAFEBABEDEADBEEFUL.toLong())
                op.setF20OverflowStr("overflow20-".repeat(20))
                ConformanceResponseFrame(omnibufPayload = op.marshalValidated())
            } catch (e: OmniBufException) {
                ConformanceResponseFrame(serializeError = e.message ?: "serialize error")
            }
        }

        if (req.testOpaqueSpliceShrink) {
            return try {
                op.setF1Uint32(1)
                op.setF2Uint64(2L)
                op.setF3Sint32(-1)
                op.setF4Sint64(-2L)
                op.setF5Bool(false)
                op.setF6String("s")
                op.setF7Bytes(byteArrayOf(0x01))
                op.setF8SubMsg(OmniBufAllTypesSubMsg().setId(1).setLabel("x").setFlag(false).setScore(-1L))
                op.setF9StringArr(listOf("a"))
                op.setF10Uint32Arr(listOf(7))
                op.setF11SubMsgArr(listOf(OmniBufAllTypesSubMsg().setId(1).setLabel("e").setFlag(true).setScore(1L)))
                op.setF12MapStrUint(mapOf("k" to 1L))
                op.setF13Float32(0.5f)
                op.setF14Float64(-0.25)
                op.setF15Fixed32(7)
                op.setF16Fixed64(9L)
                op.setF20OverflowStr("z")
                ConformanceResponseFrame(omnibufPayload = op.marshalValidated())
            } catch (e: OmniBufException) {
                ConformanceResponseFrame(serializeError = e.message ?: "serialize error")
            }
        }

        return try {
            ConformanceResponseFrame(
                omnibufPayload = msg.encodeOmniBuf(MarshalOptions.of(deterministic = true, selfDescribing = req.selfDescribing))
            )
        } catch (e: OmniBufException) {
            ConformanceResponseFrame(serializeError = e.message ?: "serialize error")
        }
    }

    private fun handlePluginEditions2023(req: ConformanceRequestFrame, payload: ByteArray): ConformanceResponseFrame {
        val staleChild = OmniBufEditions2023Child().setId(999).setNote("stale")
        val msg = OmniBufTestEditions2023()
            .setExplicitInt(999)
            .setExplicitBool(true)
            .setExplicitString("stale")
            .setExplicitBytes(byteArrayOf(0xFF.toByte()))
            .setExplicitDouble(99.5)
            .setStatus(Editions2023Status.EDITIONS2023_STATUS_PAUSED_VALUE)
            .setImplicitCount(999)
            .setImplicitFlag(true)
            .setChild(staleChild)
            .setDelimitedChild(staleChild)
            .setPackedVals(listOf(999))
            .setExpandedVals(listOf(999))
            .setScores(mapOf("stale" to 999))
            .setChoiceText("stale")

        try {
            OmniBufTestEditions2023.unmarshalInto(payload, msg)
        } catch (e: OmniBufException) {
            return ConformanceResponseFrame(parseError = e.message ?: "parse error")
        }

        val op = OpaqueTestEditions2023(payload)
        if (!opaqueEditions2023Matches(op, msg)) {
            return ConformanceResponseFrame(parseError = "opaque TestEditions2023 getter mismatch")
        }
        return try {
            ConformanceResponseFrame(
                omnibufPayload = msg.encodeOmniBuf(MarshalOptions.of(deterministic = true, selfDescribing = req.selfDescribing))
            )
        } catch (e: OmniBufException) {
            ConformanceResponseFrame(serializeError = e.message ?: "serialize error")
        }
    }

    private fun opaqueChild2023Matches(op: OpaqueEditions2023Child?, want: OmniBufEditions2023Child?): Boolean {
        if (op == null || want == null) return op == null && want == null
        return op.hasId() == want.hasId() && op.getId() == want.getId() &&
            op.hasNote() == want.hasNote() && op.getNote() == want.getNote()
    }

    private fun opaqueEditions2023Matches(op: OpaqueTestEditions2023, msg: OmniBufTestEditions2023): Boolean =
        op.hasExplicitInt() == msg.hasExplicitInt() && op.getExplicitInt() == msg.getExplicitInt() &&
            op.hasExplicitBool() == msg.hasExplicitBool() && op.getExplicitBool() == msg.getExplicitBool() &&
            op.hasExplicitString() == msg.hasExplicitString() && op.getExplicitString() == msg.getExplicitString() &&
            op.hasExplicitBytes() == msg.hasExplicitBytes() && op.getExplicitBytes().contentEquals(msg.getExplicitBytes()) &&
            op.hasExplicitDouble() == msg.hasExplicitDouble() &&
            op.getExplicitDouble().toRawBits() == msg.getExplicitDouble().toRawBits() &&
            op.hasStatus() == msg.hasStatus() && op.getStatus() == msg.getStatus() &&
            op.getImplicitCount() == msg.getImplicitCount() && op.getImplicitFlag() == msg.getImplicitFlag() &&
            op.hasChild() == msg.hasChild() && opaqueChild2023Matches(op.getChild(), msg.getChild()) &&
            op.hasDelimitedChild() == msg.hasDelimitedChild() &&
            opaqueChild2023Matches(op.getDelimitedChild(), msg.getDelimitedChild()) &&
            op.getPackedVals() == msg.getPackedVals() && op.getExpandedVals() == msg.getExpandedVals() &&
            op.getScores() == msg.getScores() && op.getChoiceCase() == msg.getChoiceCase() &&
            op.getChoiceInt() == msg.getChoiceInt() && op.getChoiceText() == msg.getChoiceText() &&
            op.getChoiceFlag() == msg.getChoiceFlag() && op.hasChoiceChild() == msg.hasChoiceChild() &&
            opaqueChild2023Matches(op.getChoiceChild(), msg.getChoiceChild())

    private fun handlePluginEditions2024(req: ConformanceRequestFrame, payload: ByteArray): ConformanceResponseFrame {
        val staleChild = OmniBufEditions2024Child().setId(999).setNote("stale")
        val msg = OmniBufTestEditions2024()
            .setExplicitInt(999)
            .setExplicitBool(true)
            .setExplicitString("stale")
            .setExplicitBytes(byteArrayOf(0xFF.toByte()))
            .setExplicitDouble(99.5)
            .setStatus(Editions2024Status.EDITIONS2024_STATUS_PAUSED_VALUE)
            .setImplicitCount(999)
            .setImplicitFlag(true)
            .setChild(staleChild)
            .setDelimitedChild(staleChild)
            .setPackedVals(listOf(999))
            .setExpandedVals(listOf(999))
            .setScores(mapOf("stale" to 999))
            .setChoiceText("stale")

        try {
            OmniBufTestEditions2024.unmarshalInto(payload, msg)
        } catch (e: OmniBufException) {
            return ConformanceResponseFrame(parseError = e.message ?: "parse error")
        }

        val op = OpaqueTestEditions2024(payload)
        if (!opaqueEditions2024Matches(op, msg)) {
            return ConformanceResponseFrame(parseError = "opaque TestEditions2024 getter mismatch")
        }
        return try {
            ConformanceResponseFrame(
                omnibufPayload = msg.encodeOmniBuf(MarshalOptions.of(deterministic = true, selfDescribing = req.selfDescribing))
            )
        } catch (e: OmniBufException) {
            ConformanceResponseFrame(serializeError = e.message ?: "serialize error")
        }
    }

    private fun opaqueChild2024Matches(op: OpaqueEditions2024Child?, want: OmniBufEditions2024Child?): Boolean {
        if (op == null || want == null) return op == null && want == null
        return op.hasId() == want.hasId() && op.getId() == want.getId() &&
            op.hasNote() == want.hasNote() && op.getNote() == want.getNote()
    }

    private fun opaqueEditions2024Matches(op: OpaqueTestEditions2024, msg: OmniBufTestEditions2024): Boolean =
        op.hasExplicitInt() == msg.hasExplicitInt() && op.getExplicitInt() == msg.getExplicitInt() &&
            op.hasExplicitBool() == msg.hasExplicitBool() && op.getExplicitBool() == msg.getExplicitBool() &&
            op.hasExplicitString() == msg.hasExplicitString() && op.getExplicitString() == msg.getExplicitString() &&
            op.hasExplicitBytes() == msg.hasExplicitBytes() && op.getExplicitBytes().contentEquals(msg.getExplicitBytes()) &&
            op.hasExplicitDouble() == msg.hasExplicitDouble() &&
            op.getExplicitDouble().toRawBits() == msg.getExplicitDouble().toRawBits() &&
            op.hasStatus() == msg.hasStatus() && op.getStatus() == msg.getStatus() &&
            op.getImplicitCount() == msg.getImplicitCount() && op.getImplicitFlag() == msg.getImplicitFlag() &&
            op.hasChild() == msg.hasChild() && opaqueChild2024Matches(op.getChild(), msg.getChild()) &&
            op.hasDelimitedChild() == msg.hasDelimitedChild() &&
            opaqueChild2024Matches(op.getDelimitedChild(), msg.getDelimitedChild()) &&
            op.getPackedVals() == msg.getPackedVals() && op.getExpandedVals() == msg.getExpandedVals() &&
            op.getScores() == msg.getScores() && op.getChoiceCase() == msg.getChoiceCase() &&
            op.getChoiceInt() == msg.getChoiceInt() && op.getChoiceText() == msg.getChoiceText() &&
            op.getChoiceFlag() == msg.getChoiceFlag() && op.hasChoiceChild() == msg.hasChoiceChild() &&
            opaqueChild2024Matches(op.getChoiceChild(), msg.getChoiceChild())

    private fun handlePluginEditions2026(req: ConformanceRequestFrame, payload: ByteArray): ConformanceResponseFrame {
        val staleChild = OmniBufEditions2026Child().setId(999).setNote("stale")
        val msg = OmniBufTestEditions2026()
            .setExplicitInt(999)
            .setExplicitBool(true)
            .setExplicitString("stale")
            .setExplicitBytes(byteArrayOf(0xFF.toByte()))
            .setExplicitDouble(99.5)
            .setStatus(Editions2026Status.EDITIONS2026_STATUS_PAUSED_VALUE)
            .setImplicitCount(999)
            .setImplicitFlag(true)
            .setChild(staleChild)
            .setDelimitedChild(staleChild)
            .setPackedVals(listOf(999))
            .setExpandedVals(listOf(999))
            .setScores(mapOf("stale" to 999))
            .setChoiceText("stale")

        try {
            OmniBufTestEditions2026.unmarshalInto(payload, msg)
        } catch (e: OmniBufException) {
            return ConformanceResponseFrame(parseError = e.message ?: "parse error")
        }

        val op = OpaqueTestEditions2026(payload)
        if (!opaqueEditions2026Matches(op, msg)) {
            return ConformanceResponseFrame(parseError = "opaque TestEditions2026 getter mismatch")
        }
        return try {
            ConformanceResponseFrame(
                omnibufPayload = msg.encodeOmniBuf(MarshalOptions.of(deterministic = true, selfDescribing = req.selfDescribing))
            )
        } catch (e: OmniBufException) {
            ConformanceResponseFrame(serializeError = e.message ?: "serialize error")
        }
    }

    private fun opaqueChild2026Matches(op: OpaqueEditions2026Child?, want: OmniBufEditions2026Child?): Boolean {
        if (op == null || want == null) return op == null && want == null
        return op.hasId() == want.hasId() && op.getId() == want.getId() &&
            op.hasNote() == want.hasNote() && op.getNote() == want.getNote()
    }

    private fun opaqueEditions2026Matches(op: OpaqueTestEditions2026, msg: OmniBufTestEditions2026): Boolean =
        op.hasExplicitInt() == msg.hasExplicitInt() && op.getExplicitInt() == msg.getExplicitInt() &&
            op.hasExplicitBool() == msg.hasExplicitBool() && op.getExplicitBool() == msg.getExplicitBool() &&
            op.hasExplicitString() == msg.hasExplicitString() && op.getExplicitString() == msg.getExplicitString() &&
            op.hasExplicitBytes() == msg.hasExplicitBytes() && op.getExplicitBytes().contentEquals(msg.getExplicitBytes()) &&
            op.hasExplicitDouble() == msg.hasExplicitDouble() &&
            op.getExplicitDouble().toRawBits() == msg.getExplicitDouble().toRawBits() &&
            op.hasStatus() == msg.hasStatus() && op.getStatus() == msg.getStatus() &&
            op.getImplicitCount() == msg.getImplicitCount() && op.getImplicitFlag() == msg.getImplicitFlag() &&
            op.hasChild() == msg.hasChild() && opaqueChild2026Matches(op.getChild(), msg.getChild()) &&
            op.hasDelimitedChild() == msg.hasDelimitedChild() &&
            opaqueChild2026Matches(op.getDelimitedChild(), msg.getDelimitedChild()) &&
            op.getPackedVals() == msg.getPackedVals() && op.getExpandedVals() == msg.getExpandedVals() &&
            op.getScores() == msg.getScores() && op.getChoiceCase() == msg.getChoiceCase() &&
            op.getChoiceInt() == msg.getChoiceInt() && op.getChoiceText() == msg.getChoiceText() &&
            op.getChoiceFlag() == msg.getChoiceFlag() && op.hasChoiceChild() == msg.hasChoiceChild() &&
            opaqueChild2026Matches(op.getChoiceChild(), msg.getChoiceChild())

    private fun checkSpliceAliasedPrefix(packet: ByteArray) {
        val appendDirty: (WireEncoder, Int) -> Unit = { enc, fnum -> enc.writeUint(fnum, 1L shl 40) }
        val spliced = OpaqueSplicer.spliceFields(packet, 0, packet.size, 1L shl 1, 2, appendDirty)
        for (prefixLen in intArrayOf(0, 3, 32)) {
            val prefix = ByteArray(prefixLen) { 0xA5.toByte() }
            val storage = ByteArray(prefixLen + packet.size + 512)
            prefix.copyInto(storage, 0)
            packet.copyInto(storage, prefixLen)

            val want = ByteArray(prefixLen + spliced.size)
            prefix.copyInto(want, 0)
            spliced.copyInto(want, prefixLen)

            val aliasedTarget = WireEncoder(storage, prefixLen)
            val got = OpaqueSplicer.spliceFields(storage, prefixLen, packet.size, 1L shl 1, 2, appendDirty, aliasedTarget)
            if (!got.contentEquals(want)) {
                throw IllegalStateException("opaque splice with $prefixLen-byte aliased prefix changed prefix or output")
            }
            if (!storage.copyOfRange(prefixLen, prefixLen + packet.size).contentEquals(packet)) {
                throw IllegalStateException("opaque splice with $prefixLen-byte aliased prefix modified source packet")
            }
        }
    }

    // ========================================================================
    // Tier 2: Standard Protobuf / protobuf-kotlin
    // ========================================================================

    private fun handleProtobufTypes(req: ConformanceRequestFrame, payload: ByteArray): ConformanceResponseFrame {
        val opts = MarshalOptions.of(deterministic = true, selfDescribing = req.selfDescribing)
        return when (req.messageType) {
            "omnibuf.bench.PeerUpdate" -> {
                val b = PeerUpdate.newBuilder()
                    .setAsn(999999)
                    .setRouterId("stale-router")
                    .setActive(true)
                    .addTags("stale-tag")
                    .addPrefixes(999)
                    .setLocation(Location.newBuilder().setCity("stale-city").build())
                    .addNeighbors(Neighbor.newBuilder().setPeerAsn(999).build())
                    .setSequence(999999L)
                runProtobufRoundTrip(payload, b, opts)
            }
            "omnibuf.conformance.TestAllTypes" -> {
                val b = TestAllTypes.newBuilder()
                    .setF1Uint32(999999)
                    .setF5Bool(true)
                    .setF6String("stale-str")
                    .setF7Bytes(ByteString.copyFrom(byteArrayOf(0xFF.toByte())))
                    .setF8SubMsg(AllTypesSubMsg.newBuilder().setId(999).setLabel("stale").build())
                    .addF9StringArr("stale")
                    .addF10Uint32Arr(999)
                    .addF11SubMsgArr(AllTypesSubMsg.newBuilder().setId(999).build())
                    .putF12MapStrUint("stale", 999L)
                    .setF20OverflowStr("stale-overflow")
                runProtobufRoundTrip(payload, b, opts)
            }
            "omnibuf.conformance.TestEditions2023" -> {
                val stale = Editions2023Child.newBuilder().setId(999).setNote("stale").build()
                val b = TestEditions2023.newBuilder()
                    .setExplicitInt(999).setExplicitBool(true).setExplicitString("stale")
                    .setExplicitBytes(ByteString.copyFrom(byteArrayOf(0xFF.toByte())))
                    .setExplicitDouble(99.5).setStatus(Editions2023Status.EDITIONS2023_STATUS_PAUSED)
                    .setImplicitCount(999).setImplicitFlag(true)
                    .setChild(stale).setDelimitedChild(stale)
                    .addPackedVals(999).addExpandedVals(999).putScores("stale", 999).setChoiceText("stale")
                runProtobufRoundTrip(payload, b, opts)
            }
            "omnibuf.conformance.TestEditions2024" -> {
                val stale = Editions2024Child.newBuilder().setId(999).setNote("stale").build()
                val b = TestEditions2024.newBuilder()
                    .setExplicitInt(999).setExplicitBool(true).setExplicitString("stale")
                    .setExplicitBytes(ByteString.copyFrom(byteArrayOf(0xFF.toByte())))
                    .setExplicitDouble(99.5).setStatus(Editions2024Status.EDITIONS2024_STATUS_PAUSED)
                    .setImplicitCount(999).setImplicitFlag(true)
                    .setChild(stale).setDelimitedChild(stale)
                    .addPackedVals(999).addExpandedVals(999).putScores("stale", 999).setChoiceText("stale")
                runProtobufRoundTrip(payload, b, opts)
            }
            "omnibuf.conformance.TestEditions2026" -> {
                val stale = Editions2026Child.newBuilder().setId(999).setNote("stale").build()
                val b = TestEditions2026.newBuilder()
                    .setExplicitInt(999).setExplicitBool(true).setExplicitString("stale")
                    .setExplicitBytes(ByteString.copyFrom(byteArrayOf(0xFF.toByte())))
                    .setExplicitDouble(99.5).setStatus(Editions2026Status.EDITIONS2026_STATUS_PAUSED)
                    .setImplicitCount(999).setImplicitFlag(true)
                    .setChild(stale).setDelimitedChild(stale)
                    .addPackedVals(999).addExpandedVals(999).putScores("stale", 999).setChoiceText("stale")
                runProtobufRoundTrip(payload, b, opts)
            }
            else -> ConformanceResponseFrame(
                skipped = "protobuf types tier exercises PeerUpdate, TestAllTypes, and Editions 2023/2024/2026"
            )
        }
    }

    private fun runProtobufRoundTrip(
        payload: ByteArray,
        builder: com.google.protobuf.Message.Builder,
        opts: MarshalOptions,
    ): ConformanceResponseFrame {
        try {
            OmniBufProtobuf.unmarshal(payload, builder)
        } catch (e: OmniBufException) {
            return ConformanceResponseFrame(parseError = e.message ?: "parse error")
        }
        return try {
            ConformanceResponseFrame(omnibufPayload = OmniBufProtobuf.marshal(builder.build(), opts))
        } catch (e: OmniBufException) {
            ConformanceResponseFrame(serializeError = e.message ?: "serialize error")
        }
    }

    // ========================================================================
    // Tier 3: kotlinx.serialization (@Serializable + @OmniBufField)
    // ========================================================================

    private fun handleAnnotatedStruct(req: ConformanceRequestFrame, payload: ByteArray): ConformanceResponseFrame {
        val format = OmniBuf(MarshalOptions.of(deterministic = true, selfDescribing = req.selfDescribing))
        return when (req.messageType) {
            "omnibuf.bench.PeerUpdate" -> roundTripSerializable<AnnotatedPeerUpdate>(format, payload)
            "omnibuf.conformance.TreeNode" -> roundTripSerializable<TreeNode>(format, payload)
            "omnibuf.conformance.NestedCluster" -> roundTripSerializable<NestedCluster>(format, payload)
            else -> roundTripSerializable<AnnotatedTestAllTypes>(format, payload)
        }
    }

    private inline fun <reified T> roundTripSerializable(format: OmniBuf, payload: ByteArray): ConformanceResponseFrame {
        val msg: T = try {
            format.decodeFromByteArray(payload)
        } catch (e: OmniBufException) {
            return ConformanceResponseFrame(parseError = e.message ?: "parse error")
        }
        return try {
            ConformanceResponseFrame(omnibufPayload = format.encodeToByteArray(msg))
        } catch (e: OmniBufException) {
            ConformanceResponseFrame(serializeError = e.message ?: "serialize error")
        }
    }
}
