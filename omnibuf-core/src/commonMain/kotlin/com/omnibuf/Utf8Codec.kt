package com.omnibuf

/**
 * Pure Kotlin Multiplatform strict RFC 3629 UTF-8 validator, encoder, decoder, and comparator.
 * Rejects overlong sequences, UTF-16 surrogates (U+D800..U+DFFF), and codepoints > U+10FFFF.
 */
public object Utf8Codec {
    private val EMPTY_BYTES = ByteArray(0)

    public fun isValidUtf8(buf: ByteArray, off: Int = 0, len: Int = buf.size - off): Boolean {
        if (off < 0 || len < 0 || len > buf.size - off) return false
        val end = off + len
        var i = off
        while (i < end) {
            val b0 = buf[i++].toInt()
            if (b0 >= 0) continue
            val u0 = b0 and 0xFF
            if (u0 < 0xC2) return false
            if (u0 <= 0xDF) {
                if (i >= end) return false
                val b1 = buf[i++].toInt() and 0xFF
                if ((b1 and 0xC0) != 0x80) return false
            } else if (u0 <= 0xEF) {
                if (end - i < 2) return false
                val b1 = buf[i++].toInt() and 0xFF
                val b2 = buf[i++].toInt() and 0xFF
                if ((b1 and 0xC0) != 0x80 || (b2 and 0xC0) != 0x80) return false
                if (u0 == 0xE0 && b1 < 0xA0) return false
                if (u0 == 0xED && b1 >= 0xA0) return false
            } else if (u0 <= 0xF4) {
                if (end - i < 3) return false
                val b1 = buf[i++].toInt() and 0xFF
                val b2 = buf[i++].toInt() and 0xFF
                val b3 = buf[i++].toInt() and 0xFF
                if ((b1 and 0xC0) != 0x80 || (b2 and 0xC0) != 0x80 || (b3 and 0xC0) != 0x80) return false
                if (u0 == 0xF0 && b1 < 0x90) return false
                if (u0 == 0xF4 && b1 > 0x8F) return false
            } else {
                return false
            }
        }
        return true
    }

    public fun decodeStrict(buf: ByteArray, off: Int = 0, len: Int = buf.size - off): String {
        if (off < 0 || len < 0 || len > buf.size - off) {
            throw OmniBufException("omnibuf: string slice out of bounds")
        }
        if (len == 0) return ""
        val end = off + len
        if (isPureAsciiFast(buf, off, len)) {
            return platformDecodeAscii(buf, off, len)
        }
        val chars = CharArray(len)
        var i = off
        var outPos = 0
        while (i < end) {
            val b0 = buf[i++].toInt()
            if (b0 >= 0) {
                chars[outPos++] = b0.toChar()
                continue
            }
            val u0 = b0 and 0xFF
            if (u0 < 0xC2) throw OmniBufException("omnibuf: invalid UTF-8 in WireString")
            if (u0 <= 0xDF) {
                if (i >= end) throw OmniBufException("omnibuf: invalid UTF-8 in WireString")
                val b1 = buf[i++].toInt() and 0xFF
                if ((b1 and 0xC0) != 0x80) throw OmniBufException("omnibuf: invalid UTF-8 in WireString")
                chars[outPos++] = (((u0 and 0x1F) shl 6) or (b1 and 0x3F)).toChar()
            } else if (u0 <= 0xEF) {
                if (end - i < 2) throw OmniBufException("omnibuf: invalid UTF-8 in WireString")
                val b1 = buf[i++].toInt() and 0xFF
                val b2 = buf[i++].toInt() and 0xFF
                if ((b1 and 0xC0) != 0x80 ||
                    (b2 and 0xC0) != 0x80 ||
                    (u0 == 0xE0 && b1 < 0xA0) ||
                    (u0 == 0xED && b1 >= 0xA0)
                ) {
                    throw OmniBufException("omnibuf: invalid UTF-8 in WireString")
                }
                chars[outPos++] = (((u0 and 0x0F) shl 12) or ((b1 and 0x3F) shl 6) or (b2 and 0x3F)).toChar()
            } else if (u0 <= 0xF4) {
                if (end - i < 3) throw OmniBufException("omnibuf: invalid UTF-8 in WireString")
                val b1 = buf[i++].toInt() and 0xFF
                val b2 = buf[i++].toInt() and 0xFF
                val b3 = buf[i++].toInt() and 0xFF
                if ((b1 and 0xC0) != 0x80 ||
                    (b2 and 0xC0) != 0x80 ||
                    (b3 and 0xC0) != 0x80 ||
                    (u0 == 0xF0 && b1 < 0x90) ||
                    (u0 == 0xF4 && b1 > 0x8F)
                ) {
                    throw OmniBufException("omnibuf: invalid UTF-8 in WireString")
                }
                val u = (((u0 and 0x07) shl 18) or ((b1 and 0x3F) shl 12) or ((b2 and 0x3F) shl 6) or (b3 and 0x3F)) - 0x10000
                chars[outPos++] = (0xD800 or (u ushr 10)).toChar()
                chars[outPos++] = (0xDC00 or (u and 0x3FF)).toChar()
            } else {
                throw OmniBufException("omnibuf: invalid UTF-8 in WireString")
            }
        }
        return chars.concatToString(0, outPos)
    }

    private fun isPureAsciiFast(buf: ByteArray, off: Int, len: Int): Boolean {
        val end = off + len
        if (len >= 8) {
            var acc = PrefixVarint.getLongLE(buf, end - 8)
            val last = end - 8
            var i = off
            while (i < last) {
                acc = acc or PrefixVarint.getLongLE(buf, i)
                i += 8
            }
            return (acc and -0x7F7F_7F7F_7F7F_7F80L) == 0L
        }
        if (len >= 4) {
            return ((PrefixVarint.getIntLE(buf, off) or PrefixVarint.getIntLE(buf, end - 4)) and -0x7F7F_7F80) == 0
        }
        var m = buf[off].toInt()
        if (len > 1) {
            m = m or buf[off + 1].toInt() or buf[end - 1].toInt()
        }
        return m >= 0
    }

    public fun utf8ByteLength(s: String): Int {
        val n = s.length
        var bytes = 0
        var i = 0
        while (i < n) {
            val c = s[i].code
            if (c < 0x80) {
                bytes += 1
            } else if (c < 0x800) {
                bytes += 2
            } else if (c in 0xD800..0xDBFF) {
                if (i + 1 < n && s[i + 1].code in 0xDC00..0xDFFF) {
                    bytes += 4
                    i++
                } else {
                    throw OmniBufException("omnibuf: unpaired UTF-16 surrogate in WireString")
                }
            } else if (c in 0xDC00..0xDFFF) {
                throw OmniBufException("omnibuf: unpaired UTF-16 surrogate in WireString")
            } else {
                bytes += 3
            }
            i++
        }
        return bytes
    }

    public fun encodeStrictInto(s: String, dst: ByteArray, startPos: Int): Int {
        val n = s.length
        var p = startPos
        var i = 0
        while (i < n) {
            val c = s[i].code
            if (c < 0x80) {
                dst[p++] = c.toByte()
            } else if (c < 0x800) {
                dst[p++] = (0xC0 or (c ushr 6)).toByte()
                dst[p++] = (0x80 or (c and 0x3F)).toByte()
            } else if (c in 0xD800..0xDBFF) {
                if (i + 1 < n && s[i + 1].code in 0xDC00..0xDFFF) {
                    val low = s[++i].code
                    val cp = 0x10000 + (((c - 0xD800) shl 10) or (low - 0xDC00))
                    dst[p++] = (0xF0 or (cp ushr 18)).toByte()
                    dst[p++] = (0x80 or ((cp ushr 12) and 0x3F)).toByte()
                    dst[p++] = (0x80 or ((cp ushr 6) and 0x3F)).toByte()
                    dst[p++] = (0x80 or (cp and 0x3F)).toByte()
                } else {
                    throw OmniBufException("omnibuf: unpaired UTF-16 surrogate in WireString")
                }
            } else if (c in 0xDC00..0xDFFF) {
                throw OmniBufException("omnibuf: unpaired UTF-16 surrogate in WireString")
            } else {
                dst[p++] = (0xE0 or (c ushr 12)).toByte()
                dst[p++] = (0x80 or ((c ushr 6) and 0x3F)).toByte()
                dst[p++] = (0x80 or (c and 0x3F)).toByte()
            }
            i++
        }
        return p
    }

    public fun encodeStrict(s: String): ByteArray {
        if (s.isEmpty()) return EMPTY_BYTES
        return platformEncodeUtf8Strict(s)
    }

    /**
     * Comparator ordering strings by exact unsigned UTF-8 byte / Unicode codepoint order.
     */
    public val UTF8_ORDER: Comparator<String> = Comparator { a, b -> compareUtf8(a, b) }

    public fun compareUtf8(a: String, b: String): Int {
        if (a === b) return 0
        val na = a.length
        val nb = b.length
        var ia = 0
        var ib = 0
        while (ia < na && ib < nb) {
            val ca = a[ia].code
            val cb = b[ib].code
            if (ca == cb && (ca < 0xD800 || ca > 0xDFFF)) {
                ia++
                ib++
                continue
            }
            if (ca < 0xD800 && cb < 0xD800) {
                return ca - cb
            }
            val cpa: Int
            if (ca in 0xD800..0xDBFF && ia + 1 < na && a[ia + 1].code in 0xDC00..0xDFFF) {
                cpa = 0x10000 + (((ca - 0xD800) shl 10) or (a[ia + 1].code - 0xDC00))
                ia += 2
            } else {
                cpa = ca
                ia += 1
            }
            val cpb: Int
            if (cb in 0xD800..0xDBFF && ib + 1 < nb && b[ib + 1].code in 0xDC00..0xDFFF) {
                cpb = 0x10000 + (((cb - 0xD800) shl 10) or (b[ib + 1].code - 0xDC00))
                ib += 2
            } else {
                cpb = cb
                ib += 1
            }
            if (cpa != cpb) return cpa.compareTo(cpb)
        }
        return (na - ia).compareTo(nb - ib)
    }
}
