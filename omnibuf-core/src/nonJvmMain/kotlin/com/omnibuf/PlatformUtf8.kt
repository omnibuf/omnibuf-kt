package com.omnibuf

internal actual fun platformEncodeUtf8Strict(s: String): ByteArray {
    val len = Utf8Codec.utf8ByteLength(s)
    val out = ByteArray(len)
    Utf8Codec.encodeStrictInto(s, out, 0)
    return out
}

internal actual fun platformEncodeUtf8Into(s: String, dst: ByteArray, dstPos: Int): Int =
    Utf8Codec.encodeStrictInto(s, dst, dstPos) - dstPos

internal actual fun platformWriteStringDirect(dst: ByteArray, pos: Int, s: String): Int {
    val utf8Len = Utf8Codec.utf8ByteLength(s)
    val p = PrefixVarint.writeUint32(dst, pos, utf8Len)
    return Utf8Codec.encodeStrictInto(s, dst, p)
}

internal actual fun platformDecodeAscii(buf: ByteArray, off: Int, len: Int): String {
    val chars = CharArray(len)
    for (i in 0 until len) {
        chars[i] = buf[off + i].toInt().toChar()
    }
    return chars.concatToString()
}

internal actual fun platformAcquireEncoder(): WireEncoder = WireEncoder(512)

internal actual fun platformGetIntLE(buf: ByteArray, pos: Int): Int =
    (buf[pos].toInt() and 0xFF) or
        ((buf[pos + 1].toInt() and 0xFF) shl 8) or
        ((buf[pos + 2].toInt() and 0xFF) shl 16) or
        ((buf[pos + 3].toInt() and 0xFF) shl 24)

internal actual fun platformSetIntLE(buf: ByteArray, pos: Int, v: Int) {
    buf[pos] = v.toByte()
    buf[pos + 1] = (v ushr 8).toByte()
    buf[pos + 2] = (v ushr 16).toByte()
    buf[pos + 3] = (v ushr 24).toByte()
}

internal actual fun platformGetLongLE(buf: ByteArray, pos: Int): Long =
    (buf[pos].toLong() and 0xFFL) or
        ((buf[pos + 1].toLong() and 0xFFL) shl 8) or
        ((buf[pos + 2].toLong() and 0xFFL) shl 16) or
        ((buf[pos + 3].toLong() and 0xFFL) shl 24) or
        ((buf[pos + 4].toLong() and 0xFFL) shl 32) or
        ((buf[pos + 5].toLong() and 0xFFL) shl 40) or
        ((buf[pos + 6].toLong() and 0xFFL) shl 48) or
        ((buf[pos + 7].toLong() and 0xFFL) shl 56)

internal actual fun platformSetLongLE(buf: ByteArray, pos: Int, v: Long) {
    buf[pos] = v.toByte()
    buf[pos + 1] = (v ushr 8).toByte()
    buf[pos + 2] = (v ushr 16).toByte()
    buf[pos + 3] = (v ushr 24).toByte()
    buf[pos + 4] = (v ushr 32).toByte()
    buf[pos + 5] = (v ushr 40).toByte()
    buf[pos + 6] = (v ushr 48).toByte()
    buf[pos + 7] = (v ushr 56).toByte()
}
