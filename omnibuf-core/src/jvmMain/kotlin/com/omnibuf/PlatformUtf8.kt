package com.omnibuf

import java.nio.charset.StandardCharsets

internal actual fun platformEncodeUtf8Strict(s: String): ByteArray {
    val utf8 = s.toByteArray(StandardCharsets.UTF_8)
    // Java's UTF-8 encoder replaces unpaired UTF-16 surrogates with '?' (0x3F).
    for (b in utf8) {
        if (b == 0x3F.toByte()) {
            checkNoUnpairedSurrogates(s)
            break
        }
    }
    return utf8
}

internal actual fun platformDecodeAscii(buf: ByteArray, off: Int, len: Int): String =
    String(buf, off, len, StandardCharsets.ISO_8859_1)

private fun checkNoUnpairedSurrogates(s: String) {
    val n = s.length
    var i = 0
    while (i < n) {
        val c = s[i]
        if (c.isSurrogate()) {
            if (c.isHighSurrogate() && i + 1 < n && s[i + 1].isLowSurrogate()) {
                i++
            } else {
                throw OmniBufException("omnibuf: unpaired UTF-16 surrogate in WireString")
            }
        }
        i++
    }
}
