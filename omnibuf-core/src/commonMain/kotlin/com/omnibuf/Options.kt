package com.omnibuf

/**
 * Options controlling OmniBuf encoding behavior.
 */
public data class MarshalOptions(
    val deterministic: Boolean = false,
    val selfDescribing: Boolean = false,
) {
    public fun withDeterministic(value: Boolean): MarshalOptions = copy(deterministic = value)
    public fun withSelfDescribing(value: Boolean): MarshalOptions = copy(selfDescribing = value)

    public companion object {
        public val DEFAULT: MarshalOptions = MarshalOptions(deterministic = false, selfDescribing = false)
        public val DETERMINISTIC: MarshalOptions = MarshalOptions(deterministic = true, selfDescribing = false)
        public val SELF_DESCRIBING: MarshalOptions = MarshalOptions(deterministic = false, selfDescribing = true)
        public val DETERMINISTIC_SELF_DESCRIBING: MarshalOptions =
            MarshalOptions(deterministic = true, selfDescribing = true)

        public fun of(deterministic: Boolean, selfDescribing: Boolean): MarshalOptions =
            when {
                deterministic && selfDescribing -> DETERMINISTIC_SELF_DESCRIBING
                deterministic -> DETERMINISTIC
                selfDescribing -> SELF_DESCRIBING
                else -> DEFAULT
            }
    }
}

/**
 * Safety and resource limits enforced during OmniBuf decoding and validation.
 */
public data class UnmarshalOptions(
    val maxMessageBytes: Int = DEFAULT_MAX_MESSAGE_BYTES,
    val maxCollectionElements: Int = DEFAULT_MAX_COLLECTION_ELEMENTS,
    val maxNestingDepth: Int = DEFAULT_MAX_NESTING_DEPTH,
) {
    init {
        if (maxMessageBytes < 0) {
            throw OmniBufException("omnibuf: maxMessageBytes must be >= 0")
        }
        if (maxCollectionElements < 0) {
            throw OmniBufException("omnibuf: maxCollectionElements must be >= 0")
        }
        if (maxNestingDepth < 0) {
            throw OmniBufException("omnibuf: maxNestingDepth must be >= 0")
        }
    }

    public companion object {
        public const val DEFAULT_MAX_MESSAGE_BYTES: Int = 64 * 1024 * 1024
        public const val DEFAULT_MAX_COLLECTION_ELEMENTS: Int = 1_000_000
        public const val DEFAULT_MAX_NESTING_DEPTH: Int = WireType.MAX_CONTAINER_DEPTH

        public val DEFAULT: UnmarshalOptions = UnmarshalOptions()
    }
}
