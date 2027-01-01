@file:OptIn(ExperimentalSerializationApi::class)

package com.omnibuf.bench

import com.omnibuf.conformance.ConformanceModels.AnnotatedLocation
import com.omnibuf.conformance.ConformanceModels.AnnotatedNeighbor
import com.omnibuf.conformance.ConformanceModels.AnnotatedPeerUpdate
import com.omnibuf.pb.bench.Location
import com.omnibuf.pb.bench.Neighbor
import com.omnibuf.pb.bench.OmniBufLocation
import com.omnibuf.pb.bench.OmniBufNeighbor
import com.omnibuf.pb.bench.OmniBufPeerUpdate
import com.omnibuf.pb.bench.OpaquePeerUpdate
import com.omnibuf.pb.bench.PeerUpdate
import com.omnibuf.pb.bench.location
import com.omnibuf.pb.bench.neighbor
import com.omnibuf.pb.bench.peerUpdate
import com.omnibuf.protobuf.OmniBufProtobuf
import com.omnibuf.serialization.OmniBuf
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import kotlinx.serialization.protobuf.ProtoIntegerType
import kotlinx.serialization.protobuf.ProtoNumber
import kotlinx.serialization.protobuf.ProtoType
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * Reproducible 6-category Kotlin PeerUpdate benchmark suite comparing:
 * - OmniBuf (Generated) via protoc-gen-omnibuf-kt + OpaquePeerUpdate
 * - OmniBuf (kotlinx.serialization) via omnibuf-serialization
 * - OmniBuf (Protobuf) via omnibuf-protobuf
 * - Protobuf (protobuf-kotlin)
 * - kotlinx.serialization.protobuf
 * - kotlinx.serialization.json
 *
 * Exports structured results to `testdata/benchmarks.json`.
 */
object BenchmarkMain {
    private const val FULL_WARMUP_NANOS = 400_000_000L
    private const val FULL_MEASURE_NANOS = 600_000_000L
    private const val SMOKE_WARMUP_NANOS = 5_000_000L
    private const val SMOKE_MEASURE_NANOS = 10_000_000L

    private const val INITIAL_SEQ = 9_876_543_210L
    private const val LARGE_DC_BYTES = 20_480
    private const val LARGE_ROUTER_BYTES = 18_432

    @Volatile
    @JvmField
    var SINK: Long = 0L

    @Volatile
    @JvmField
    var BYTE_SINK: ByteArray? = null

    private fun consumeBytes(out: ByteArray): Long {
        BYTE_SINK = out
        val len = out.size
        val v = if (len == 0) 0L else ((out[0].toLong() and 0xFFL) xor ((out[len - 1].toLong() and 0xFFL) shl 8) xor len.toLong())
        SINK = SINK xor v
        return v
    }

    // ========================================================================
    // kotlinx.serialization.protobuf & kotlinx.serialization.json models
    // ========================================================================

    @Serializable
    data class KxLocation(
        @ProtoNumber(1) @SerialName("region") val region: String = "",
        @ProtoNumber(2) @SerialName("datacenter") val datacenter: String = "",
        @ProtoNumber(3) @SerialName("city") val city: String = "",
        @ProtoNumber(4) @SerialName("rack") val rack: UInt = 0u,
        @ProtoNumber(5) @SerialName("latitude") val latitude: Float = 0.0f,
        @ProtoNumber(6) @SerialName("longitude") val longitude: Float = 0.0f,
    )

    @Serializable
    data class KxNeighbor(
        @ProtoNumber(1) @SerialName("peer_asn") val peerAsn: UInt = 0u,
        @ProtoNumber(2) @SerialName("router") val router: String = "",
        @ProtoNumber(3) @SerialName("latency_us") val latencyUs: UInt = 0u,
        @ProtoNumber(4) @SerialName("established") val established: Boolean = false,
    )

    @Serializable
    data class KxPeerUpdate(
        @ProtoNumber(1) @SerialName("asn") val asn: UInt = 0u,
        @ProtoNumber(2) @SerialName("router_id") val routerId: String = "",
        @ProtoNumber(3) @SerialName("active") val active: Boolean = false,
        @ProtoNumber(4) @SerialName("uptime_sec") val uptimeSec: ULong = 0uL,
        @ProtoNumber(5) @ProtoType(ProtoIntegerType.SIGNED) @SerialName("rssi_dbm") val rssiDbm: Int = 0,
        @ProtoNumber(6) @SerialName("cpu_load") val cpuLoad: Double = 0.0,
        @ProtoNumber(7) @SerialName("tags") val tags: List<String> = emptyList(),
        @ProtoNumber(8) @SerialName("prefixes") val prefixes: List<UInt> = emptyList(),
        @ProtoNumber(9) @SerialName("location") val location: KxLocation? = null,
        @ProtoNumber(10) @SerialName("neighbors") val neighbors: List<KxNeighbor> = emptyList(),
        @ProtoNumber(11) @SerialName("sequence") val sequence: ULong = 0uL,
    )

    // ========================================================================
    // Report JSON models (exact schema matching omnibuf-java/testdata/benchmarks.json)
    // ========================================================================

    @Serializable
    data class BenchmarkResultEntry(
        val name: String,
        val nsPerOp: Long,
        val opsPerSec: Long,
        val wireBytes: Int? = null,
        val highlight: Boolean? = null,
        val baseline: Boolean? = null,
    )

    @Serializable
    data class BenchmarkCategory(
        val id: String,
        val title: String,
        val unit: String,
        val results: List<BenchmarkResultEntry>,
    )

    @Serializable
    data class BenchmarkReport(
        val language: String,
        val runtime: String,
        val platform: String,
        val arch: String,
        val cpu: String,
        val workload: String,
        val categories: List<BenchmarkCategory>,
    )

    private val SAMPLE_PREFIXES_INT = listOf(
        167_772_160,
        172_032_000,
        3_232_235_520L.toInt(),
        2_886_729_728L.toInt(),
        134_744_072,
        134_743_040,
    )

    private val SAMPLE_PREFIXES_UINT = SAMPLE_PREFIXES_INT.map { it.toUInt() }

    private fun buildGeneratedSample(dcOverride: String?, firstNeighborRouter: String?, repeat: Int): OmniBufPeerUpdate {
        val base = listOf(
            OmniBufNeighbor().setPeerAsn(3356).setRouter(firstNeighborRouter ?: "ae0.fra1.level3.net").setLatencyUs(850).setEstablished(true),
            OmniBufNeighbor().setPeerAsn(1299).setRouter("ffm-b5-link.telia.net").setLatencyUs(920).setEstablished(true),
            OmniBufNeighbor().setPeerAsn(174).setRouter("be2040.ccr41.fra03.atlas.cogentco.com").setLatencyUs(1120).setEstablished(true),
            OmniBufNeighbor().setPeerAsn(2914).setRouter("ae-12.r24.frnkge08.de.bb.gin.ntt.net").setLatencyUs(980).setEstablished(false),
        )
        val neighbors = ArrayList<OmniBufNeighbor>(base.size * repeat)
        repeat(repeat) { neighbors.addAll(base) }
        return OmniBufPeerUpdate()
            .setAsn(64512)
            .setRouterId("edge-rtr-fra01.core.backbone.net")
            .setActive(true)
            .setUptimeSec(1_849_203L)
            .setRssiDbm(-62)
            .setCpuLoad(0.42875)
            .setTags(listOf("tier1", "ebgp", "eu-central", "ixp-de-cix"))
            .setPrefixes(SAMPLE_PREFIXES_INT)
            .setLocation(
                OmniBufLocation()
                    .setRegion("eu-central-1")
                    .setDatacenter(dcOverride ?: "FRA-Equinix-FR5")
                    .setCity("Frankfurt")
                    .setRack(42)
                    .setLatitude(50.1109f)
                    .setLongitude(8.6821f)
            )
            .setNeighbors(neighbors)
            .setSequence(INITIAL_SEQ)
    }

    private fun buildAnnotatedSample(dcOverride: String?, firstNeighborRouter: String?, repeat: Int): AnnotatedPeerUpdate {
        val base = listOf(
            AnnotatedNeighbor(3356u, firstNeighborRouter ?: "ae0.fra1.level3.net", 850u, true),
            AnnotatedNeighbor(1299u, "ffm-b5-link.telia.net", 920u, true),
            AnnotatedNeighbor(174u, "be2040.ccr41.fra03.atlas.cogentco.com", 1120u, true),
            AnnotatedNeighbor(2914u, "ae-12.r24.frnkge08.de.bb.gin.ntt.net", 980u, false),
        )
        val neighbors = ArrayList<AnnotatedNeighbor>(base.size * repeat)
        repeat(repeat) { neighbors.addAll(base) }
        return AnnotatedPeerUpdate(
            asn = 64512u,
            routerId = "edge-rtr-fra01.core.backbone.net",
            active = true,
            uptimeSec = 1_849_203uL,
            rssiDbm = -62,
            cpuLoad = 0.42875,
            tags = listOf("tier1", "ebgp", "eu-central", "ixp-de-cix"),
            prefixes = SAMPLE_PREFIXES_UINT,
            location = AnnotatedLocation("eu-central-1", dcOverride ?: "FRA-Equinix-FR5", "Frankfurt", 42u, 50.1109f, 8.6821f),
            neighbors = neighbors,
            sequence = INITIAL_SEQ.toULong(),
        )
    }

    private fun buildProtobufSample(dcOverride: String?, firstNeighborRouter: String?, repeat: Int): PeerUpdate {
        val base = listOf(
            neighbor { peerAsn = 3356; router = firstNeighborRouter ?: "ae0.fra1.level3.net"; latencyUs = 850; established = true },
            neighbor { peerAsn = 1299; router = "ffm-b5-link.telia.net"; latencyUs = 920; established = true },
            neighbor { peerAsn = 174; router = "be2040.ccr41.fra03.atlas.cogentco.com"; latencyUs = 1120; established = true },
            neighbor { peerAsn = 2914; router = "ae-12.r24.frnkge08.de.bb.gin.ntt.net"; latencyUs = 980; established = false },
        )
        return peerUpdate {
            asn = 64512
            routerId = "edge-rtr-fra01.core.backbone.net"
            active = true
            uptimeSec = 1_849_203L
            rssiDbm = -62
            cpuLoad = 0.42875
            tags.addAll(listOf("tier1", "ebgp", "eu-central", "ixp-de-cix"))
            prefixes.addAll(SAMPLE_PREFIXES_INT)
            location = location {
                region = "eu-central-1"
                datacenter = dcOverride ?: "FRA-Equinix-FR5"
                city = "Frankfurt"
                rack = 42
                latitude = 50.1109f
                longitude = 8.6821f
            }
            repeat(repeat) { neighbors.addAll(base) }
            sequence = INITIAL_SEQ
        }
    }

    private fun buildKxSample(dcOverride: String?, firstNeighborRouter: String?, repeat: Int): KxPeerUpdate {
        val base = listOf(
            KxNeighbor(3356u, firstNeighborRouter ?: "ae0.fra1.level3.net", 850u, true),
            KxNeighbor(1299u, "ffm-b5-link.telia.net", 920u, true),
            KxNeighbor(174u, "be2040.ccr41.fra03.atlas.cogentco.com", 1120u, true),
            KxNeighbor(2914u, "ae-12.r24.frnkge08.de.bb.gin.ntt.net", 980u, false),
        )
        val neighbors = ArrayList<KxNeighbor>(base.size * repeat)
        repeat(repeat) { neighbors.addAll(base) }
        return KxPeerUpdate(
            asn = 64512u,
            routerId = "edge-rtr-fra01.core.backbone.net",
            active = true,
            uptimeSec = 1_849_203uL,
            rssiDbm = -62,
            cpuLoad = 0.42875,
            tags = listOf("tier1", "ebgp", "eu-central", "ixp-de-cix"),
            prefixes = SAMPLE_PREFIXES_UINT,
            location = KxLocation("eu-central-1", dcOverride ?: "FRA-Equinix-FR5", "Frankfurt", 42u, 50.1109f, 8.6821f),
            neighbors = neighbors,
            sequence = INITIAL_SEQ.toULong(),
        )
    }

    // ========================================================================
    // Full 11-Field Checksum & Lightweight Decode Digest
    // ========================================================================

    private fun mixLong(h: Long, v: Long): Long {
        var x = h xor v
        x = x xor (x ushr 33)
        x *= -0xae502812aa7333L // 0xff51afd7ed558ccdL
        x = x xor (x ushr 33)
        return x
    }

    private fun mixString(h: Long, s: String?): Long {
        if (s == null) return mixLong(h, 0L)
        var acc = mixLong(h, s.length.toLong())
        for (c in s) acc = acc * 31L + c.code
        return acc
    }

    private fun checksumGenerated(m: OmniBufPeerUpdate): Long {
        var h = -0x61c8864680b583ebL
        h = mixLong(h, m.getAsn().toLong() and 0xFFFF_FFFFL)
        h = mixString(h, m.getRouterId())
        h = mixLong(h, if (m.getActive()) 1L else 0L)
        h = mixLong(h, m.getUptimeSec())
        h = mixLong(h, m.getRssiDbm().toLong())
        h = mixLong(h, m.getCpuLoad().toRawBits())
        h = mixLong(h, m.getTags().size.toLong())
        for (t in m.getTags()) h = mixString(h, t)
        h = mixLong(h, m.getPrefixes().size.toLong())
        for (p in m.getPrefixes()) h = mixLong(h, p.toLong() and 0xFFFF_FFFFL)
        m.getLocation()?.let { loc ->
            h = mixString(h, loc.getRegion())
            h = mixString(h, loc.getDatacenter())
            h = mixString(h, loc.getCity())
            h = mixLong(h, loc.getRack().toLong() and 0xFFFF_FFFFL)
            h = mixLong(h, loc.getLatitude().toRawBits().toLong())
            h = mixLong(h, loc.getLongitude().toRawBits().toLong())
        }
        h = mixLong(h, m.getNeighbors().size.toLong())
        for (nb in m.getNeighbors()) {
            h = mixLong(h, nb.getPeerAsn().toLong() and 0xFFFF_FFFFL)
            h = mixString(h, nb.getRouter())
            h = mixLong(h, nb.getLatencyUs().toLong() and 0xFFFF_FFFFL)
            h = mixLong(h, if (nb.getEstablished()) 1L else 0L)
        }
        h = mixLong(h, m.getSequence())
        return h
    }

    private fun checksumAnnotated(m: AnnotatedPeerUpdate): Long {
        var h = -0x61c8864680b583ebL
        h = mixLong(h, m.asn.toLong())
        h = mixString(h, m.routerId)
        h = mixLong(h, if (m.active) 1L else 0L)
        h = mixLong(h, m.uptimeSec.toLong())
        h = mixLong(h, m.rssiDbm.toLong())
        h = mixLong(h, m.cpuLoad.toRawBits())
        h = mixLong(h, m.tags.size.toLong())
        for (t in m.tags) h = mixString(h, t)
        h = mixLong(h, m.prefixes.size.toLong())
        for (p in m.prefixes) h = mixLong(h, p.toLong())
        m.location?.let { loc ->
            h = mixString(h, loc.region)
            h = mixString(h, loc.datacenter)
            h = mixString(h, loc.city)
            h = mixLong(h, loc.rack.toLong())
            h = mixLong(h, loc.latitude.toRawBits().toLong())
            h = mixLong(h, loc.longitude.toRawBits().toLong())
        }
        h = mixLong(h, m.neighbors.size.toLong())
        for (nb in m.neighbors) {
            h = mixLong(h, nb.peerAsn.toLong())
            h = mixString(h, nb.router)
            h = mixLong(h, nb.latencyUs.toLong())
            h = mixLong(h, if (nb.established) 1L else 0L)
        }
        h = mixLong(h, m.sequence.toLong())
        return h
    }

    private fun checksumProtobuf(m: PeerUpdate): Long {
        var h = -0x61c8864680b583ebL
        h = mixLong(h, m.asn.toLong() and 0xFFFF_FFFFL)
        h = mixString(h, m.routerId)
        h = mixLong(h, if (m.active) 1L else 0L)
        h = mixLong(h, m.uptimeSec)
        h = mixLong(h, m.rssiDbm.toLong())
        h = mixLong(h, m.cpuLoad.toRawBits())
        h = mixLong(h, m.tagsCount.toLong())
        for (i in 0 until m.tagsCount) h = mixString(h, m.getTags(i))
        h = mixLong(h, m.prefixesCount.toLong())
        for (i in 0 until m.prefixesCount) h = mixLong(h, m.getPrefixes(i).toLong() and 0xFFFF_FFFFL)
        if (m.hasLocation()) {
            val loc = m.location
            h = mixString(h, loc.region)
            h = mixString(h, loc.datacenter)
            h = mixString(h, loc.city)
            h = mixLong(h, loc.rack.toLong() and 0xFFFF_FFFFL)
            h = mixLong(h, loc.latitude.toRawBits().toLong())
            h = mixLong(h, loc.longitude.toRawBits().toLong())
        }
        h = mixLong(h, m.neighborsCount.toLong())
        for (i in 0 until m.neighborsCount) {
            val nb = m.getNeighbors(i)
            h = mixLong(h, nb.peerAsn.toLong() and 0xFFFF_FFFFL)
            h = mixString(h, nb.router)
            h = mixLong(h, nb.latencyUs.toLong() and 0xFFFF_FFFFL)
            h = mixLong(h, if (nb.established) 1L else 0L)
        }
        h = mixLong(h, m.sequence)
        return h
    }

    private fun checksumKx(m: KxPeerUpdate): Long {
        var h = -0x61c8864680b583ebL
        h = mixLong(h, m.asn.toLong())
        h = mixString(h, m.routerId)
        h = mixLong(h, if (m.active) 1L else 0L)
        h = mixLong(h, m.uptimeSec.toLong())
        h = mixLong(h, m.rssiDbm.toLong())
        h = mixLong(h, m.cpuLoad.toRawBits())
        h = mixLong(h, m.tags.size.toLong())
        for (t in m.tags) h = mixString(h, t)
        h = mixLong(h, m.prefixes.size.toLong())
        for (p in m.prefixes) h = mixLong(h, p.toLong())
        m.location?.let { loc ->
            h = mixString(h, loc.region)
            h = mixString(h, loc.datacenter)
            h = mixString(h, loc.city)
            h = mixLong(h, loc.rack.toLong())
            h = mixLong(h, loc.latitude.toRawBits().toLong())
            h = mixLong(h, loc.longitude.toRawBits().toLong())
        }
        h = mixLong(h, m.neighbors.size.toLong())
        for (nb in m.neighbors) {
            h = mixLong(h, nb.peerAsn.toLong())
            h = mixString(h, nb.router)
            h = mixLong(h, nb.latencyUs.toLong())
            h = mixLong(h, if (nb.established) 1L else 0L)
        }
        h = mixLong(h, m.sequence.toLong())
        return h
    }

    private fun touch(s: String?): Long = if (s.isNullOrEmpty()) 0L else (s.length + s[0].code).toLong()

    private fun digestGenerated(m: OmniBufPeerUpdate): Long {
        var h = (m.getAsn().toLong() and 0xFFFF_FFFFL) + touch(m.getRouterId()) +
            (if (m.getActive()) 1L else 0L) + m.getUptimeSec() + m.getRssiDbm() +
            m.getCpuLoad().toRawBits() + m.getSequence()
        for (t in m.getTags()) h += touch(t)
        for (p in m.getPrefixes()) h += (p.toLong() and 0xFFFF_FFFFL)
        m.getLocation()?.let { l ->
            h += touch(l.getRegion()) + touch(l.getDatacenter()) + touch(l.getCity()) +
                (l.getRack().toLong() and 0xFFFF_FFFFL) + l.getLatitude().toRawBits() + l.getLongitude().toRawBits()
        }
        for (nb in m.getNeighbors()) {
            h += (nb.getPeerAsn().toLong() and 0xFFFF_FFFFL) + touch(nb.getRouter()) +
                (nb.getLatencyUs().toLong() and 0xFFFF_FFFFL) + (if (nb.getEstablished()) 1L else 0L)
        }
        return h
    }

    private fun digestAnnotated(m: AnnotatedPeerUpdate): Long {
        var h = m.asn.toLong() + touch(m.routerId) + (if (m.active) 1L else 0L) +
            m.uptimeSec.toLong() + m.rssiDbm + m.cpuLoad.toRawBits() + m.sequence.toLong()
        for (t in m.tags) h += touch(t)
        for (p in m.prefixes) h += p.toLong()
        m.location?.let { l ->
            h += touch(l.region) + touch(l.datacenter) + touch(l.city) +
                l.rack.toLong() + l.latitude.toRawBits() + l.longitude.toRawBits()
        }
        for (nb in m.neighbors) {
            h += nb.peerAsn.toLong() + touch(nb.router) + nb.latencyUs.toLong() + (if (nb.established) 1L else 0L)
        }
        return h
    }

    private fun digestProtobuf(m: PeerUpdate): Long {
        var h = (m.asn.toLong() and 0xFFFF_FFFFL) + touch(m.routerId) +
            (if (m.active) 1L else 0L) + m.uptimeSec + m.rssiDbm +
            m.cpuLoad.toRawBits() + m.sequence
        for (i in 0 until m.tagsCount) h += touch(m.getTags(i))
        for (i in 0 until m.prefixesCount) h += (m.getPrefixes(i).toLong() and 0xFFFF_FFFFL)
        if (m.hasLocation()) {
            val l = m.location
            h += touch(l.region) + touch(l.datacenter) + touch(l.city) +
                (l.rack.toLong() and 0xFFFF_FFFFL) + l.latitude.toRawBits() + l.longitude.toRawBits()
        }
        for (i in 0 until m.neighborsCount) {
            val nb = m.getNeighbors(i)
            h += (nb.peerAsn.toLong() and 0xFFFF_FFFFL) + touch(nb.router) +
                (nb.latencyUs.toLong() and 0xFFFF_FFFFL) + (if (nb.established) 1L else 0L)
        }
        return h
    }

    private fun digestKx(m: KxPeerUpdate): Long {
        var h = m.asn.toLong() + touch(m.routerId) + (if (m.active) 1L else 0L) +
            m.uptimeSec.toLong() + m.rssiDbm + m.cpuLoad.toRawBits() + m.sequence.toLong()
        for (t in m.tags) h += touch(t)
        for (p in m.prefixes) h += p.toLong()
        m.location?.let { l ->
            h += touch(l.region) + touch(l.datacenter) + touch(l.city) +
                l.rack.toLong() + l.latitude.toRawBits() + l.longitude.toRawBits()
        }
        for (nb in m.neighbors) {
            h += nb.peerAsn.toLong() + touch(nb.router) + nb.latencyUs.toLong() + (if (nb.established) 1L else 0L)
        }
        return h
    }

    // ========================================================================
    // Harness
    // ========================================================================

    private fun runBenchmark(
        name: String,
        wireBytes: Int?,
        highlight: Boolean,
        baseline: Boolean,
        smokeMode: Boolean,
        op: () -> Long,
    ): BenchmarkResultEntry {
        val warmupNanos = if (smokeMode) SMOKE_WARMUP_NANOS else FULL_WARMUP_NANOS
        val measureNanos = if (smokeMode) SMOKE_MEASURE_NANOS else FULL_MEASURE_NANOS
        val warmupInner = if (smokeMode) 8 else 256

        var warmupAcc = 0L
        val warmupDeadline = System.nanoTime() + warmupNanos
        while (System.nanoTime() < warmupDeadline) {
            for (i in 0 until warmupInner) warmupAcc = warmupAcc xor op()
        }
        SINK = SINK xor warmupAcc

        val calOps = if (smokeMode) 8 else 256
        val calStart = System.nanoTime()
        var calAcc = 0L
        for (i in 0 until calOps) calAcc = calAcc xor op()
        val calElapsed = max(1L, System.nanoTime() - calStart)
        SINK = SINK xor calAcc
        val targetBatchNs = if (smokeMode) 500_000L else 10_000_000L
        val batchSize = ((targetBatchNs * calOps) / calElapsed).coerceIn(1L, 16_384L).toInt()

        var totalOps = 0L
        var acc = 0L
        val start = System.nanoTime()
        var elapsed: Long
        do {
            for (i in 0 until batchSize) acc = acc xor op()
            totalOps += batchSize
            elapsed = System.nanoTime() - start
        } while (elapsed < measureNanos)
        SINK = SINK xor acc

        val exactNs = elapsed.toDouble() / totalOps.toDouble()
        val nsPerOp = max(1L, exactNs.roundToLong())
        val opsPerSec = (1_000_000_000.0 / exactNs).roundToLong()

        return BenchmarkResultEntry(
            name = name,
            nsPerOp = nsPerOp,
            opsPerSec = opsPerSec,
            wireBytes = wireBytes,
            highlight = if (highlight) true else null,
            baseline = if (baseline) true else null,
        )
    }

    private fun detectPlatform(): String {
        val os = System.getProperty("os.name", "unknown").lowercase(Locale.ROOT)
        return when {
            os.contains("mac") || os.contains("darwin") -> "darwin"
            os.contains("linux") -> "linux"
            os.contains("win") -> "windows"
            else -> os
        }
    }

    private fun detectArch(): String {
        val arch = System.getProperty("os.arch", "unknown").lowercase(Locale.ROOT)
        return when (arch) {
            "aarch64", "arm64" -> "arm64"
            "x86_64", "amd64" -> "amd64"
            else -> arch
        }
    }

    private fun detectCpu(platform: String, arch: String): String {
        if (platform == "darwin") {
            try {
                val proc = ProcessBuilder("sysctl", "-n", "machdep.cpu.brand_string").redirectErrorStream(true).start()
                BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8)).use { r ->
                    val line = r.readLine()
                    proc.waitFor()
                    if (!line.isNullOrBlank()) return line.trim()
                }
            } catch (_: Exception) {
            }
        } else if (platform == "linux") {
            try {
                val p = Path.of("/proc/cpuinfo")
                if (Files.isReadable(p)) {
                    for (line in Files.readAllLines(p, StandardCharsets.UTF_8)) {
                        if (line.startsWith("model name")) {
                            val idx = line.indexOf(':')
                            if (idx >= 0) return line.substring(idx + 1).trim()
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        return arch
    }

    private fun printTable(cat: BenchmarkCategory) {
        println()
        println("### ${cat.title}")
        val showBytes = cat.results.any { it.wireBytes != null }
        if (showBytes) {
            println(String.format(Locale.ROOT, "  %-32s %12s %16s %12s", "Codec", "ns/op", "ops/sec", "Wire Bytes"))
            println("  " + "-".repeat(76))
            for (r in cat.results) {
                println(String.format(Locale.ROOT, "  %-32s %,12d %,16d %10d B", r.name, r.nsPerOp, r.opsPerSec, r.wireBytes))
            }
        } else {
            println(String.format(Locale.ROOT, "  %-32s %12s %16s", "Codec", "ns/op", "ops/sec"))
            println("  " + "-".repeat(62))
            for (r in cat.results) {
                println(String.format(Locale.ROOT, "  %-32s %,12d %,16d", r.name, r.nsPerOp, r.opsPerSec))
            }
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val smokeMode = args.contains("--smoke")
        val json = Json { encodeDefaults = true }
        val protoBuf = ProtoBuf

        val genSample = buildGeneratedSample(null, null, 1)
        val annSample = buildAnnotatedSample(null, null, 1)
        val pbSample = buildProtobufSample(null, null, 1)
        val kxSample = buildKxSample(null, null, 1)

        val obGenBytes = genSample.encodeOmniBuf()
        val obSerBytes = OmniBuf.encodeToByteArray(annSample)
        val obPbBytes = OmniBufProtobuf.marshal(pbSample)
        val pbBytes = pbSample.toByteArray()
        val kxPbBytes = protoBuf.encodeToByteArray(kxSample)
        val kxJsonBytes = json.encodeToString(KxPeerUpdate.serializer(), kxSample).encodeToByteArray()

        check(obGenBytes.size == 365) { "Expected 365B OmniBuf PeerUpdate, got ${obGenBytes.size}" }
        check(obGenBytes.contentEquals(obSerBytes) && obGenBytes.contentEquals(obPbBytes)) {
            "OmniBuf tiers did not produce bit-identical 365B output"
        }
        check(pbBytes.size == 341) { "Expected 341B Protobuf PeerUpdate, got ${pbBytes.size}" }

        // Upfront 11-field parity checks
        val expectedChecksum = checksumGenerated(OmniBufPeerUpdate.decodeOmniBuf(obGenBytes))
        check(checksumAnnotated(OmniBuf.decodeFromByteArray(obSerBytes)) == expectedChecksum) { "OmniBuf serialization checksum mismatch" }
        check(checksumProtobuf(OmniBufProtobuf.unmarshal(obPbBytes, PeerUpdate.getDefaultInstance())) == expectedChecksum) { "OmniBuf protobuf checksum mismatch" }
        check(checksumProtobuf(PeerUpdate.parseFrom(pbBytes)) == expectedChecksum) { "Protobuf checksum mismatch" }
        check(checksumKx(protoBuf.decodeFromByteArray(kxPbBytes)) == expectedChecksum) { "kx.protobuf checksum mismatch" }
        check(checksumKx(json.decodeFromString(KxPeerUpdate.serializer(), kxJsonBytes.decodeToString())) == expectedChecksum) { "kx.json checksum mismatch" }

        // Category 5: Large embedded message (>16 KiB)
        val largeDc = "d".repeat(LARGE_DC_BYTES)
        val largeRouter = "n".repeat(LARGE_ROUTER_BYTES)
        val largeGenSample = buildGeneratedSample(largeDc, largeRouter, 1)
        val largeAnnSample = buildAnnotatedSample(largeDc, largeRouter, 1)
        val largePbSample = buildProtobufSample(largeDc, largeRouter, 1)
        val largeKxSample = buildKxSample(largeDc, largeRouter, 1)

        val largeObGenBytes = largeGenSample.encodeOmniBuf()
        val largeObSerBytes = OmniBuf.encodeToByteArray(largeAnnSample)
        val largeObPbBytes = OmniBufProtobuf.marshal(largePbSample)
        val largePbBytes = largePbSample.toByteArray()
        val largeKxPbBytes = protoBuf.encodeToByteArray(largeKxSample)
        val largeKxJsonBytes = json.encodeToString(KxPeerUpdate.serializer(), largeKxSample).encodeToByteArray()
        check(largeObGenBytes.size == 39_255) { "Expected 39255B large OmniBuf, got ${largeObGenBytes.size}" }
        check(largeObGenBytes.contentEquals(largeObSerBytes) && largeObGenBytes.contentEquals(largeObPbBytes))

        // Category 6: Embedded message growth (32 neighbors)
        val manyGenSample = buildGeneratedSample(null, null, 8)
        val manyPbSample = buildProtobufSample(null, null, 8)
        val manyKxSample = buildKxSample(null, null, 8)
        val manyObBytes = manyGenSample.encodeOmniBuf()
        val manyPbBytes = manyPbSample.toByteArray()
        val manyKxPbBytes = protoBuf.encodeToByteArray(manyKxSample)
        val manyKxJsonBytes = json.encodeToString(KxPeerUpdate.serializer(), manyKxSample).encodeToByteArray()

        val jdkVer = Runtime.version().version().joinToString(".")
        val runtime = "Kotlin ${KotlinVersion.CURRENT} / OpenJDK $jdkVer"
        val platform = detectPlatform()
        val arch = detectArch()
        val cpu = detectCpu(platform, arch)

        println("================================================================================")
        println("OmniBuf-Kt Benchmark Suite${if (smokeMode) " [SMOKE]" else ""} ($runtime / $platform-$arch / $cpu)")
        println("Workload: Canonical PeerUpdate (${obGenBytes.size}B OmniBuf, ${pbBytes.size}B Protobuf, ${kxJsonBytes.size}B JSON)")
        println("================================================================================")

        // 1. encode
        val encodeCat = BenchmarkCategory(
            id = "encode",
            title = "Full Message Encode Speed",
            unit = "ns",
            results = listOf(
                runBenchmark("OmniBuf (Generated)", obGenBytes.size, highlight = true, baseline = true, smokeMode = smokeMode) {
                    consumeBytes(genSample.encodeOmniBuf())
                },
                runBenchmark("OmniBuf (kotlinx.serialization)", obSerBytes.size, highlight = true, baseline = false, smokeMode = smokeMode) {
                    consumeBytes(OmniBuf.encodeToByteArray(annSample))
                },
                runBenchmark("OmniBuf (Protobuf)", obPbBytes.size, highlight = true, baseline = false, smokeMode = smokeMode) {
                    consumeBytes(OmniBufProtobuf.marshal(pbSample))
                },
                runBenchmark("Protobuf (protobuf-kotlin)", pbBytes.size, highlight = false, baseline = false, smokeMode = smokeMode) {
                    consumeBytes(pbSample.toByteArray())
                },
                runBenchmark("kotlinx.serialization.protobuf", kxPbBytes.size, highlight = false, baseline = false, smokeMode = smokeMode) {
                    consumeBytes(protoBuf.encodeToByteArray(kxSample))
                },
                runBenchmark("kotlinx.serialization.json", kxJsonBytes.size, highlight = false, baseline = false, smokeMode = smokeMode) {
                    consumeBytes(json.encodeToString(KxPeerUpdate.serializer(), kxSample).encodeToByteArray())
                },
            ).sortedBy { it.nsPerOp },
        )
        printTable(encodeCat)

        // 2. decode
        val decodeCat = BenchmarkCategory(
            id = "decode",
            title = "Full Message Decode Speed",
            unit = "ns",
            results = listOf(
                runBenchmark("OmniBuf (Generated)", null, highlight = true, baseline = true, smokeMode = smokeMode) {
                    digestGenerated(OmniBufPeerUpdate.decodeOmniBuf(obGenBytes))
                },
                runBenchmark("OmniBuf (kotlinx.serialization)", null, highlight = true, baseline = false, smokeMode = smokeMode) {
                    digestAnnotated(OmniBuf.decodeFromByteArray(obSerBytes))
                },
                runBenchmark("OmniBuf (Protobuf)", null, highlight = true, baseline = false, smokeMode = smokeMode) {
                    digestProtobuf(OmniBufProtobuf.unmarshal(obPbBytes, PeerUpdate.getDefaultInstance()))
                },
                runBenchmark("Protobuf (protobuf-kotlin)", null, highlight = false, baseline = false, smokeMode = smokeMode) {
                    digestProtobuf(PeerUpdate.parseFrom(pbBytes))
                },
                runBenchmark("kotlinx.serialization.protobuf", null, highlight = false, baseline = false, smokeMode = smokeMode) {
                    digestKx(protoBuf.decodeFromByteArray(kxPbBytes))
                },
                runBenchmark("kotlinx.serialization.json", null, highlight = false, baseline = false, smokeMode = smokeMode) {
                    digestKx(json.decodeFromString(KxPeerUpdate.serializer(), kxJsonBytes.decodeToString()))
                },
            ).sortedBy { it.nsPerOp },
        )
        printTable(decodeCat)

        // 3. lookup_city (nested-read)
        val lookupCat = BenchmarkCategory(
            id = "lookup_city",
            title = "Read a Single Nested Field",
            unit = "ns",
            results = listOf(
                runBenchmark("OmniBuf (Generated)", null, highlight = true, baseline = true, smokeMode = smokeMode) {
                    val city = OpaquePeerUpdate(obGenBytes).getLocation()?.getCity() ?: ""
                    check(city == "Frankfurt")
                    city[0].code.toLong()
                },
                runBenchmark("Protobuf (protobuf-kotlin)", null, highlight = false, baseline = false, smokeMode = smokeMode) {
                    val city = PeerUpdate.parseFrom(pbBytes).location.city
                    check(city == "Frankfurt")
                    city[0].code.toLong()
                },
                runBenchmark("kotlinx.serialization.protobuf", null, highlight = false, baseline = false, smokeMode = smokeMode) {
                    val city = protoBuf.decodeFromByteArray<KxPeerUpdate>(kxPbBytes).location?.city ?: ""
                    check(city == "Frankfurt")
                    city[0].code.toLong()
                },
                runBenchmark("kotlinx.serialization.json", null, highlight = false, baseline = false, smokeMode = smokeMode) {
                    val city = json.decodeFromString(KxPeerUpdate.serializer(), kxJsonBytes.decodeToString()).location?.city ?: ""
                    check(city == "Frankfurt")
                    city[0].code.toLong()
                },
            ).sortedBy { it.nsPerOp },
        )
        printTable(lookupCat)

        // 4. mutate_sequence (splice)
        val mutateCat = BenchmarkCategory(
            id = "mutate_sequence",
            title = "Selective Single-Field Mutation",
            unit = "ns",
            results = listOf(
                runBenchmark("OmniBuf (Generated)", null, highlight = true, baseline = true, smokeMode = smokeMode) {
                    val view = OpaquePeerUpdate(obGenBytes)
                    val loc = view.getLocation()
                    if (loc != null && loc.getCity() == "Frankfurt") {
                        view.setSequence(view.getSequence() + 1L)
                    }
                    consumeBytes(view.marshal())
                },
                runBenchmark("Protobuf (protobuf-kotlin)", null, highlight = false, baseline = false, smokeMode = smokeMode) {
                    val parsed = PeerUpdate.parseFrom(pbBytes)
                    val b = parsed.toBuilder()
                    if (parsed.location.city == "Frankfurt") b.setSequence(parsed.sequence + 1L)
                    consumeBytes(b.build().toByteArray())
                },
                runBenchmark("kotlinx.serialization.protobuf", null, highlight = false, baseline = false, smokeMode = smokeMode) {
                    val m = protoBuf.decodeFromByteArray<KxPeerUpdate>(kxPbBytes)
                    val updated = if (m.location?.city == "Frankfurt") m.copy(sequence = m.sequence + 1uL) else m
                    consumeBytes(protoBuf.encodeToByteArray(updated))
                },
                runBenchmark("kotlinx.serialization.json", null, highlight = false, baseline = false, smokeMode = smokeMode) {
                    val m = json.decodeFromString(KxPeerUpdate.serializer(), kxJsonBytes.decodeToString())
                    val updated = if (m.location?.city == "Frankfurt") m.copy(sequence = m.sequence + 1uL) else m
                    consumeBytes(json.encodeToString(KxPeerUpdate.serializer(), updated).encodeToByteArray())
                },
            ).sortedBy { it.nsPerOp },
        )
        printTable(mutateCat)

        // 5. encode_nested_shift (large-embed)
        val largeEncodeCat = BenchmarkCategory(
            id = "encode_nested_shift",
            title = "Large Embedded Message Encode",
            unit = "ns",
            results = listOf(
                runBenchmark("OmniBuf (Generated)", largeObGenBytes.size, highlight = true, baseline = true, smokeMode = smokeMode) {
                    consumeBytes(largeGenSample.encodeOmniBuf())
                },
                runBenchmark("OmniBuf (kotlinx.serialization)", largeObSerBytes.size, highlight = true, baseline = false, smokeMode = smokeMode) {
                    consumeBytes(OmniBuf.encodeToByteArray(largeAnnSample))
                },
                runBenchmark("OmniBuf (Protobuf)", largeObPbBytes.size, highlight = true, baseline = false, smokeMode = smokeMode) {
                    consumeBytes(OmniBufProtobuf.marshal(largePbSample))
                },
                runBenchmark("Protobuf (protobuf-kotlin)", largePbBytes.size, highlight = false, baseline = false, smokeMode = smokeMode) {
                    consumeBytes(largePbSample.toByteArray())
                },
                runBenchmark("kotlinx.serialization.protobuf", largeKxPbBytes.size, highlight = false, baseline = false, smokeMode = smokeMode) {
                    consumeBytes(protoBuf.encodeToByteArray(largeKxSample))
                },
                runBenchmark("kotlinx.serialization.json", largeKxJsonBytes.size, highlight = false, baseline = false, smokeMode = smokeMode) {
                    consumeBytes(json.encodeToString(KxPeerUpdate.serializer(), largeKxSample).encodeToByteArray())
                },
            ).sortedBy { it.nsPerOp },
        )
        printTable(largeEncodeCat)

        // 6. mutate_embedded_grow (growth)
        val growCat = BenchmarkCategory(
            id = "mutate_embedded_grow",
            title = "Embedded Message Growth",
            unit = "ns",
            results = listOf(
                runBenchmark("OmniBuf (Generated)", null, highlight = true, baseline = true, smokeMode = smokeMode) {
                    val view = OpaquePeerUpdate(manyObBytes)
                    val loc = view.getLocation()
                    if (loc != null && loc.getCity() == "Frankfurt") {
                        view.setLocation(
                            OmniBufLocation()
                                .setRegion(loc.getRegion())
                                .setDatacenter(largeDc)
                                .setCity(loc.getCity())
                                .setRack(loc.getRack())
                                .setLatitude(loc.getLatitude())
                                .setLongitude(loc.getLongitude())
                        )
                    }
                    consumeBytes(view.marshal())
                },
                runBenchmark("Protobuf (protobuf-kotlin)", null, highlight = false, baseline = false, smokeMode = smokeMode) {
                    val parsed = PeerUpdate.parseFrom(manyPbBytes)
                    val b = parsed.toBuilder()
                    if (parsed.location.city == "Frankfurt") {
                        b.setLocation(parsed.location.toBuilder().setDatacenter(largeDc).build())
                    }
                    consumeBytes(b.build().toByteArray())
                },
                runBenchmark("kotlinx.serialization.protobuf", null, highlight = false, baseline = false, smokeMode = smokeMode) {
                    val m = protoBuf.decodeFromByteArray<KxPeerUpdate>(manyKxPbBytes)
                    val updated = if (m.location?.city == "Frankfurt") m.copy(location = m.location.copy(datacenter = largeDc)) else m
                    consumeBytes(protoBuf.encodeToByteArray(updated))
                },
                runBenchmark("kotlinx.serialization.json", null, highlight = false, baseline = false, smokeMode = smokeMode) {
                    val m = json.decodeFromString(KxPeerUpdate.serializer(), manyKxJsonBytes.decodeToString())
                    val updated = if (m.location?.city == "Frankfurt") m.copy(location = m.location.copy(datacenter = largeDc)) else m
                    consumeBytes(json.encodeToString(KxPeerUpdate.serializer(), updated).encodeToByteArray())
                },
            ).sortedBy { it.nsPerOp },
        )
        printTable(growCat)

        if (smokeMode) {
            println("\nSmoke verification passed across all 6 categories.")
            return
        }

        val report = BenchmarkReport(
            language = "kotlin",
            runtime = runtime,
            platform = platform,
            arch = arch,
            cpu = cpu,
            workload = "PeerUpdate",
            categories = listOf(encodeCat, decodeCat, lookupCat, mutateCat, largeEncodeCat, growCat),
        )
        val prettyJson = Json { prettyPrint = true; explicitNulls = false }
        val outPath = Path.of("testdata", "benchmarks.json")
        Files.createDirectories(outPath.parent)
        Files.writeString(outPath, prettyJson.encodeToString(BenchmarkReport.serializer(), report) + "\n", StandardCharsets.UTF_8)
        println("\nWrote structured benchmark results to ${outPath.toAbsolutePath()}")
    }
}
