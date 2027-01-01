# omnibuf-kt

Pure Kotlin Multiplatform (KMP) implementation of the [OmniBuf v1](https://omnibuf.com/spec/v1) binary wire format.

## Modules

| Module | Artifact | Targets | Purpose |
| --- | --- | --- | --- |
| `omnibuf-core` | `com.omnibuf:omnibuf-kt` | JVM (JDK 17+ / Android), macOS arm64, Linux x64/arm64, iOS arm64/simulator, JS, WasmJs | Zero-dependency wire codec, Prefix-Varints, `WireEncoder`, `WireDecoder`, `OpaqueReader`, `OpaqueSplicer`, Field #0 `SchemaMeta`, and `DecodeBlind` |
| `omnibuf-serialization` | `com.omnibuf:omnibuf-kt-serialization` | All KMP targets | `kotlinx.serialization` `BinaryFormat` (`OmniBuf`) and `@OmniBufField` / `@OmniBufMessage` annotations |
| `omnibuf-protobuf` | `com.omnibuf:omnibuf-kt-protobuf` | JVM / Android | Tier 2 bridge for `protobuf-kotlin`, `GeneratedMessage`, and `DynamicMessage` (proto2, proto3, Editions 2023/2024/2026) |
| `omnibuf-grpc` | `com.omnibuf:omnibuf-kt-grpc` | JVM / Android | gRPC `MethodDescriptor.Marshaller` (`OmniBufMarshaller`) and Connect RPC codec helper (`OmniBufConnectCodec`) |
| `protoc-gen-omnibuf-kt` | CLI plugin | JVM | `protoc` and `buf` code generator emitting pure `commonMain` Kotlin models, codecs, and lazy `Opaque` views |
| `conformance-kt` | CLI adapter | JVM | Four-tier testee binary for `omnibuf-go`'s `conformance-runner` |
| `benchmarks` | CLI runner | JVM | Six-category `PeerUpdate` benchmark suite writing `testdata/benchmarks.json` |

JVM targets emit JDK 17 bytecode, which runs on JVM 17+ and Android without requiring an Android SDK at build time.

## Quick Start

### 1. `kotlinx.serialization` (All KMP Targets)

```kotlin
import com.omnibuf.serialization.OmniBuf
import com.omnibuf.serialization.OmniBufField
import com.omnibuf.serialization.OmniBufMessage
import com.omnibuf.serialization.WireKind
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.encodeToByteArray

@Serializable
@OmniBufMessage(name = "PeerUpdate")
data class PeerUpdate(
    @OmniBufField(id = 1, name = "asn") val asn: UInt = 0u,
    @OmniBufField(id = 2, name = "router_id") val routerId: String = "",
    @OmniBufField(id = 5, wire = WireKind.SINT, name = "rssi_dbm") val rssiDbm: Int = 0,
)

val bytes = OmniBuf.encodeToByteArray(PeerUpdate(asn = 64512u, routerId = "edge-fra01", rssiDbm = -62))
val decoded = OmniBuf.decodeFromByteArray<PeerUpdate>(bytes)

// Self-describing packets include Field #0 SchemaMeta for schema-less inspection.
val selfDescribing = OmniBuf.SelfDescribing.encodeToByteArray(decoded)
```

### 2. Schema-less Blind Decode (`omnibuf-core`)

```kotlin
import com.omnibuf.DecodeBlind

val json: String = DecodeBlind.decodeBlindJson(selfDescribing)
val map: Map<String, Any?> = DecodeBlind.decodeBlind(selfDescribing)
```

### 3. `protoc-gen-omnibuf-kt` Codegen & Lazy `Opaque` Splicing

Configure `buf.gen.yaml`:

```yaml
version: v2
plugins:
  - local: ./bin/protoc-gen-omnibuf-kt
    out: src/commonMain/kotlin
```

Generated classes live in `commonMain` and need only `omnibuf-core`:

```kotlin
val view = OpaquePeerUpdate(packet)
if (view.getLocation()?.getCity() == "Frankfurt") {
    view.setSequence(view.getSequence() + 1L)
}
val updatedBytes: ByteArray = view.marshal()
```

`protoc-gen-omnibuf-kt` supports `proto2`, `proto3`, and Protobuf Editions `2023`, `2024`, and `2026` (`EXPLICIT`/`IMPLICIT` presence, `OPEN`/`CLOSED` enums, `DELIMITED` submessages, `PACKED`/`EXPANDED` repeated fields, `default` values, and `oneof`).

### 4. Standard Protobuf Interop (`omnibuf-protobuf`)

```kotlin
import com.omnibuf.MarshalOptions
import com.omnibuf.protobuf.OmniBufProtobuf

val bytes = OmniBufProtobuf.marshal(protoMessage, MarshalOptions.DETERMINISTIC)
val restored = OmniBufProtobuf.unmarshal(bytes, MyMessage.getDefaultInstance())
```

### 5. gRPC & Connect (`omnibuf-grpc`)

```kotlin
import com.omnibuf.grpc.OmniBufConnectCodec
import com.omnibuf.grpc.OmniBufMarshaller

val grpcMarshaller = OmniBufMarshaller.forSerializer(PeerUpdate.serializer())
val connectCodec = OmniBufConnectCodec.forSerializer(PeerUpdate.serializer()).withSelfDescribing(true)
```

## Conformance

Verified against `omnibuf-go`'s `conformance-runner` across all four OmniBuf v1 tiers:

| Tier | Result |
| --- | --- |
| `TIER_PLUGIN` (`protoc-gen-omnibuf-kt` + `Opaque` splicing + Editions 2023/2024/2026) | 563 passed, 0 failed |
| `TIER_PROTOBUF_TYPES` (`omnibuf-protobuf`) | 305 passed, 0 failed |
| `TIER_ANNOTATED_STRUCT` (`omnibuf-serialization`) | 275 passed, 0 failed |
| `TIER_BLIND` (`DecodeBlind` / `decodeBlindJson`) | 245 passed, 0 failed |
| **Total** | **1,388 passed, 0 skipped, 0 failed** |

## Benchmarks

Measured on Apple M1 Pro (Kotlin 2.2.10, OpenJDK 21.0.13, `PeerUpdate` canonical 11-field workload). Full results are saved in `testdata/benchmarks.json`.

| Category | OmniBuf (Generated) | Protobuf (`protobuf-kotlin`) | `kotlinx.serialization.protobuf` | `kotlinx.serialization.json` |
| --- | ---: | ---: | ---: | ---: |
| Full Message Encode (`ns/op`) | 405 (365 B) | 310 (341 B) | 1,473 (355 B) | 2,635 (803 B) |
| Full Message Decode (`ns/op`) | **713** | 1,063 | 2,883 | 5,560 |
| Read Single Nested Field (`ns/op`) | **136** | 1,044 | 2,971 | 5,022 |
| Selective Single-Field Mutation (`ns/op`) | **350** | 1,486 | 4,344 | 7,362 |
| Large Embedded Message Encode (`ns/op`) | 9,153 (39,255 B) | 4,386 (39,227 B) | 13,177 (39,241 B) | 19,030 (39,681 B) |
| Embedded Message Growth (`ns/op`) | **5,692** | 24,554 | 24,032 | 38,360 |

## Development Commands

```bash
just proto        # Lint protos and regenerate Java, protobuf-kotlin, and OmniBuf Kotlin sources
just test         # Run JVM unit tests across all modules
just kmp-compile  # Cross-compile JVM, Linux x64/arm64, JS, and WasmJs targets
just conformance  # Run all 1,388 OmniBuf v1 conformance cases
just bench        # Run all 6 benchmark categories and update testdata/benchmarks.json
just ci           # Run lint, tests, KMP cross-compilation, and conformance
```

## License

Apache License 2.0. See [LICENSE](LICENSE).
