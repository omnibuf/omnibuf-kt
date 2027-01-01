package com.omnibuf

/**
 * OmniBuf v1 4-bit wire type codes and structural constants.
 */
public object WireType {
    public const val WIRE_UINT: Int = 0
    public const val WIRE_SINT: Int = 1
    public const val WIRE_BOOL_FALSE: Int = 2
    public const val WIRE_BOOL_TRUE: Int = 3
    public const val WIRE_FIXED32: Int = 4
    public const val WIRE_FIXED64: Int = 5
    public const val WIRE_SFIXED32: Int = 6
    public const val WIRE_SFIXED64: Int = 7
    public const val WIRE_FLOAT32: Int = 8
    public const val WIRE_FLOAT64: Int = 9
    public const val WIRE_STRING: Int = 10
    public const val WIRE_BYTES: Int = 11
    public const val WIRE_SUB_MSG: Int = 12
    public const val WIRE_ARRAY: Int = 13
    public const val WIRE_MAP: Int = 14
    public const val WIRE_EXTENDED: Int = 15

    public const val MAX_FIELD_NUMBER: Int = (1 shl 29) - 1 // 536,870,911
    public const val MAX_CONTAINER_DEPTH: Int = 32
    public const val FIELD0_TAG_BYTE: Byte = 0x19.toByte() // ((0 << 4 | 12) << 1) | 1

    public fun makeTag(fieldNumber: Int, wireType: Int): Long {
        if (fieldNumber < 0 || fieldNumber > MAX_FIELD_NUMBER) {
            throw OmniBufException("omnibuf: field number out of range: $fieldNumber")
        }
        if ((wireType and 0x0F.inv()) != 0) {
            throw OmniBufException("omnibuf: invalid wire type: $wireType")
        }
        if (fieldNumber == 0 && wireType != WIRE_SUB_MSG) {
            throw OmniBufException("omnibuf: Field #0 requires WireSubMsg")
        }
        return (fieldNumber.toLong() shl 4) or wireType.toLong()
    }

    public fun isValidArrayElemWireType(wt: Int): Boolean =
        wt in 0..15 && wt != WIRE_BOOL_TRUE

    public fun isValidMapKeyWireType(wt: Int): Boolean =
        when (wt) {
            WIRE_UINT,
            WIRE_SINT,
            WIRE_BOOL_FALSE,
            WIRE_FIXED32,
            WIRE_FIXED64,
            WIRE_SFIXED32,
            WIRE_SFIXED64,
            WIRE_STRING -> true
            else -> false
        }

    public fun isValidMapValWireType(wt: Int): Boolean =
        wt in 0..15 && wt != WIRE_BOOL_TRUE

    public fun fixedElementWidth(wt: Int): Int =
        when (wt) {
            WIRE_BOOL_FALSE -> 1
            WIRE_FIXED32, WIRE_SFIXED32, WIRE_FLOAT32 -> 4
            WIRE_FIXED64, WIRE_SFIXED64, WIRE_FLOAT64 -> 8
            else -> 0
        }

    public fun nameOf(wt: Int): String =
        when (wt) {
            WIRE_UINT -> "WireUint"
            WIRE_SINT -> "WireSint"
            WIRE_BOOL_FALSE -> "WireBoolFalse"
            WIRE_BOOL_TRUE -> "WireBoolTrue"
            WIRE_FIXED32 -> "WireFixed32"
            WIRE_FIXED64 -> "WireFixed64"
            WIRE_SFIXED32 -> "WireSfixed32"
            WIRE_SFIXED64 -> "WireSfixed64"
            WIRE_FLOAT32 -> "WireFloat32"
            WIRE_FLOAT64 -> "WireFloat64"
            WIRE_STRING -> "WireString"
            WIRE_BYTES -> "WireBytes"
            WIRE_SUB_MSG -> "WireSubMsg"
            WIRE_ARRAY -> "WireArray"
            WIRE_MAP -> "WireMap"
            WIRE_EXTENDED -> "WireExtended"
            else -> "Unknown($wt)"
        }
}
