package com.omnibuf.grpc

import com.google.protobuf.Message
import com.google.protobuf.MessageOrBuilder
import com.omnibuf.MarshalOptions
import com.omnibuf.OmniBufException
import com.omnibuf.UnmarshalOptions
import com.omnibuf.protobuf.OmniBufProtobuf
import com.omnibuf.serialization.OmniBuf
import io.grpc.MethodDescriptor
import kotlinx.serialization.KSerializer
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * gRPC-Java / gRPC-Kotlin [MethodDescriptor.Marshaller] for OmniBuf v1 payloads.
 *
 * Supports:
 * - `@Serializable` Kotlin classes via [forSerializer]
 * - Standard Protobuf / `protobuf-kotlin` messages via [forProtobuf]
 * - Generated `protoc-gen-omnibuf-kt` classes via [forCodec]
 */
public class OmniBufMarshaller<T> private constructor(
    private val encodeFn: (T, MarshalOptions) -> ByteArray,
    private val decodeFn: (ByteArray, UnmarshalOptions) -> T,
    public val marshalOptions: MarshalOptions = MarshalOptions.DEFAULT,
    public val unmarshalOptions: UnmarshalOptions = UnmarshalOptions.DEFAULT,
) : MethodDescriptor.Marshaller<T> {

    public fun withDeterministic(deterministic: Boolean): OmniBufMarshaller<T> =
        OmniBufMarshaller(encodeFn, decodeFn, marshalOptions.withDeterministic(deterministic), unmarshalOptions)

    public fun withSelfDescribing(selfDescribing: Boolean): OmniBufMarshaller<T> =
        OmniBufMarshaller(encodeFn, decodeFn, marshalOptions.withSelfDescribing(selfDescribing), unmarshalOptions)

    public fun withUnmarshalOptions(options: UnmarshalOptions): OmniBufMarshaller<T> =
        OmniBufMarshaller(encodeFn, decodeFn, marshalOptions, options)

    public val codecName: String
        get() = if (marshalOptions.selfDescribing) SELF_DESCRIBING_CODEC_NAME else CODEC_NAME

    override fun stream(value: T): InputStream {
        if (value == null) throw OmniBufException("omnibuf: cannot serialize null gRPC message")
        return ByteArrayInputStream(encodeFn(value, marshalOptions))
    }

    override fun parse(stream: InputStream): T {
        val bytes = readBounded(stream, unmarshalOptions.maxMessageBytes)
        return decodeFn(bytes, unmarshalOptions)
    }

    public companion object {
        public const val CODEC_NAME: String = "omnibuf"
        public const val SELF_DESCRIBING_CODEC_NAME: String = "x-omnibuf"
        public const val CONTENT_TYPE_GRPC: String = "application/grpc+omnibuf"
        private const val STREAM_CHUNK_SIZE: Int = 4096

        public fun <T> forSerializer(
            serializer: KSerializer<T>,
            marshalOptions: MarshalOptions = MarshalOptions.DEFAULT,
            unmarshalOptions: UnmarshalOptions = UnmarshalOptions.DEFAULT,
            format: OmniBuf = OmniBuf.Default,
        ): OmniBufMarshaller<T> = OmniBufMarshaller(
            encodeFn = { value, opts -> format.encodeToByteArray(serializer, value, opts) },
            decodeFn = { bytes, opts -> format.decodeFromByteArray(serializer, bytes, opts) },
            marshalOptions = marshalOptions,
            unmarshalOptions = unmarshalOptions,
        )

        public fun <M : Message> forProtobuf(
            defaultInstance: M,
            marshalOptions: MarshalOptions = MarshalOptions.DEFAULT,
            unmarshalOptions: UnmarshalOptions = UnmarshalOptions.DEFAULT,
        ): OmniBufMarshaller<M> = OmniBufMarshaller(
            encodeFn = { value, opts -> OmniBufProtobuf.marshal(value as MessageOrBuilder, opts) },
            decodeFn = { bytes, opts -> OmniBufProtobuf.unmarshal(bytes, defaultInstance, opts) },
            marshalOptions = marshalOptions,
            unmarshalOptions = unmarshalOptions,
        )

        public fun <T> forCodec(
            encode: (T, MarshalOptions) -> ByteArray,
            decode: (ByteArray, UnmarshalOptions) -> T,
            marshalOptions: MarshalOptions = MarshalOptions.DEFAULT,
            unmarshalOptions: UnmarshalOptions = UnmarshalOptions.DEFAULT,
        ): OmniBufMarshaller<T> = OmniBufMarshaller(encode, decode, marshalOptions, unmarshalOptions)

        private fun readBounded(stream: InputStream, maxBytes: Int): ByteArray {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(STREAM_CHUNK_SIZE)
            var total = 0
            try {
                while (true) {
                    val n = stream.read(buf)
                    if (n == -1) break
                    if (n > maxBytes - total) {
                        throw OmniBufException("omnibuf: gRPC payload exceeds maxMessageBytes ($maxBytes)")
                    }
                    out.write(buf, 0, n)
                    total += n
                }
                return out.toByteArray()
            } catch (e: IOException) {
                throw OmniBufException("omnibuf: failed to read gRPC payload stream", e)
            }
        }
    }
}
