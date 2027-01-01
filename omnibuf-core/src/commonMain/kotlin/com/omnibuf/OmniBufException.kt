package com.omnibuf

/**
 * Runtime exception thrown for OmniBuf wire format framing, validation, encoding,
 * or schema constraint violations.
 */
public open class OmniBufException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/**
 * Subtype of [OmniBufException] thrown when JSON formatting encounters a non-finite
 * IEEE-754 float (`NaN` or `±Infinity`).
 */
public class NonFiniteFloatException(
    message: String,
) : OmniBufException(message)
