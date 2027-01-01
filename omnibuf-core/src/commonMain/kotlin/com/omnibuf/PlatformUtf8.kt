package com.omnibuf

internal expect fun platformEncodeUtf8Strict(s: String): ByteArray
internal expect fun platformEncodeUtf8Into(s: String, dst: ByteArray, dstPos: Int): Int
internal expect fun platformWriteStringDirect(dst: ByteArray, pos: Int, s: String): Int
internal expect fun platformDecodeAscii(buf: ByteArray, off: Int, len: Int): String
internal expect fun platformAcquireEncoder(): WireEncoder
internal expect fun platformGetIntLE(buf: ByteArray, pos: Int): Int
internal expect fun platformSetIntLE(buf: ByteArray, pos: Int, v: Int)
internal expect fun platformGetLongLE(buf: ByteArray, pos: Int): Long
internal expect fun platformSetLongLE(buf: ByteArray, pos: Int, v: Long)
