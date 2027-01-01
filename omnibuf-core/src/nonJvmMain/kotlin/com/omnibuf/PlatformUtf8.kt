package com.omnibuf

internal actual fun platformEncodeUtf8Strict(s: String): ByteArray {
    val len = Utf8Codec.utf8ByteLength(s)
    val out = ByteArray(len)
    Utf8Codec.encodeStrictInto(s, out, 0)
    return out
}

internal actual fun platformDecodeAscii(buf: ByteArray, off: Int, len: Int): String {
    val chars = CharArray(len)
    for (i in 0 until len) {
        chars[i] = buf[off + i].toInt().toChar()
    }
    return chars.concatToString()
}
