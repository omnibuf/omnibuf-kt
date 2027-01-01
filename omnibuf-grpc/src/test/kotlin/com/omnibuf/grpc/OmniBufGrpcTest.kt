package com.omnibuf.grpc

import com.omnibuf.SchemaMeta
import com.omnibuf.serialization.OmniBufField
import com.omnibuf.serialization.OmniBufMessage
import io.grpc.CallOptions
import io.grpc.MethodDescriptor
import io.grpc.ServerServiceDefinition
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.inprocess.InProcessServerBuilder
import io.grpc.stub.ClientCalls
import io.grpc.stub.ServerCalls
import kotlinx.serialization.Serializable
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

@Serializable
@OmniBufMessage(name = "PingRequest")
data class PingRequest(
    @OmniBufField(id = 1, name = "host") val host: String = "",
    @OmniBufField(id = 2, name = "seq") val seq: UInt = 0u,
)

@Serializable
@OmniBufMessage(name = "PingReply")
data class PingReply(
    @OmniBufField(id = 1, name = "ok") val ok: Boolean = false,
    @OmniBufField(id = 2, name = "echo") val echo: String = "",
)

class OmniBufGrpcTest {

    @Test
    fun inProcessGrpcUnaryRoundTripWithOmniBufMarshaller() {
        val method = MethodDescriptor.newBuilder<PingRequest, PingReply>()
            .setType(MethodDescriptor.MethodType.UNARY)
            .setFullMethodName("omnibuf.test.PingService/Ping")
            .setRequestMarshaller(OmniBufMarshaller.forSerializer(PingRequest.serializer()))
            .setResponseMarshaller(OmniBufMarshaller.forSerializer(PingReply.serializer()).withSelfDescribing(true))
            .build()

        val serverName = InProcessServerBuilder.generateName()
        val service = ServerServiceDefinition.builder("omnibuf.test.PingService")
            .addMethod(
                method,
                ServerCalls.asyncUnaryCall { req, observer ->
                    observer.onNext(PingReply(ok = true, echo = "${req.host}#${req.seq}"))
                    observer.onCompleted()
                },
            )
            .build()

        val server = InProcessServerBuilder.forName(serverName).directExecutor().addService(service).build().start()
        val channel = InProcessChannelBuilder.forName(serverName).directExecutor().build()
        try {
            val reply = ClientCalls.blockingUnaryCall(channel, method, CallOptions.DEFAULT, PingRequest("fra01", 42u))
            assertEquals(PingReply(ok = true, echo = "fra01#42"), reply)
        } finally {
            channel.shutdownNow()
            server.shutdownNow()
        }
    }

    @Test
    fun connectCodecCompactAndSelfDescribingRoundTrip() {
        val codec = OmniBufConnectCodec.forSerializer(PingRequest.serializer()).withSelfDescribing(true)
        assertEquals("x-omnibuf", codec.encodingName)
        assertEquals("application/x-omnibuf", codec.contentType)

        val bytes = codec.serialize(PingRequest("ams01", 7u))
        val meta = SchemaMeta.readField0(bytes)
        assertNotNull(meta)
        assertEquals("PingRequest", meta.typeName)
        assertEquals(PingRequest("ams01", 7u), codec.deserialize(bytes))
    }
}
