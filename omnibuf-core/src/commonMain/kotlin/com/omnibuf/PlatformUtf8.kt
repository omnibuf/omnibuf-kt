package com.omnibuf

internal expect fun platformEncodeUtf8Strict(s: String): ByteArray
internal expect fun platformDecodeAscii(buf: ByteArray, off: Int, len: Int): String
