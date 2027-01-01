package com.omnibuf.grpc

import com.google.protobuf.Message
import com.google.protobuf.MessageOrBuilder
import com.omnibuf.MarshalOptions
import com.omnibuf.UnmarshalOptions
import com.omnibuf.protobuf.OmniBufProtobuf
import com.omnibuf.serialization.OmniBuf
import kotlinx.serialization.KSerializer

/**
 * Connect-Kotlin / Wire-friendly RPC codec helpers for `application/omnibuf`
 * and `application/x-omnibuf`.
 */
public class OmniBufConnectCodec<T>(
    private val encodeFn: (T, MarshalOptions) -> ByteArray,
    private val decodeFn: (ByteArray, UnmarshalOptions) -> T,
    public val marshalOptions: MarshalOptions = MarshalOptions.DEFAULT,
    public val unmarshalOptions: UnmarshalOptions = UnmarshalOptions.DEFAULT,
) {
    public val encodingName: String
        get() = if (marshalOptions.selfDescribing) SELF_DESCRIBING_CODEC_NAME else CODEC_NAME

    public val contentType: String
        get() = if (marshalOptions.selfDescribing) "application/x-omnibuf" else "application/omnibuf"

    public fun withDeterministic(deterministic: Boolean): OmniBufConnectCodec<T> =
        OmniBufConnectCodec(encodeFn, decodeFn, marshalOptions.withDeterministic(deterministic), unmarshalOptions)

    public fun withSelfDescribing(selfDescribing: Boolean): OmniBufConnectCodec<T> =
        OmniBufConnectCodec(encodeFn, decodeFn, marshalOptions.withSelfDescribing(selfDescribing), unmarshalOptions)

    public fun withUnmarshalOptions(options: UnmarshalOptions): OmniBufConnectCodec<T> =
        OmniBufConnectCodec(encodeFn, decodeFn, marshalOptions, options)

    public fun serialize(message: T): ByteArray = encodeFn(message, marshalOptions)

    public fun deserialize(bytes: ByteArray): T = decodeFn(bytes, unmarshalOptions)

    public companion object {
        public const val CODEC_NAME: String = "omnibuf"
        public const val SELF_DESCRIBING_CODEC_NAME: String = "x-omnibuf"

        public fun <T> forSerializer(
            serializer: KSerializer<T>,
            marshalOptions: MarshalOptions = MarshalOptions.DEFAULT,
            unmarshalOptions: UnmarshalOptions = UnmarshalOptions.DEFAULT,
            format: OmniBuf = OmniBuf.Default,
        ): OmniBufConnectCodec<T> = OmniBufConnectCodec(
            encodeFn = { value, opts -> format.encodeToByteArray(serializer, value, opts) },
            decodeFn = { bytes, opts -> format.decodeFromByteArray(serializer, bytes, opts) },
            marshalOptions = marshalOptions,
            unmarshalOptions = unmarshalOptions,
        )

        public fun <M : Message> forProtobuf(
            defaultInstance: M,
            marshalOptions: MarshalOptions = MarshalOptions.DEFAULT,
            unmarshalOptions: UnmarshalOptions = UnmarshalOptions.DEFAULT,
        ): OmniBufConnectCodec<M> = OmniBufConnectCodec(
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
        ): OmniBufConnectCodec<T> = OmniBufConnectCodec(encode, decode, marshalOptions, unmarshalOptions)
    }
}
