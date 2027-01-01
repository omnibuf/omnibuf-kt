package com.omnibuf.serialization

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialInfo

/**
 * Selects the OmniBuf wire type for integer fields when overriding the default mapping.
 */
public enum class WireKind {
    /** Uses the default wire type for the Kotlin type (`WireUint` for unsigned, `WireSint` for signed). */
    DEFAULT,
    UINT,
    SINT,
    FIXED32,
    FIXED64,
    SFIXED32,
    SFIXED64,
}

/**
 * Configures the OmniBuf field number, wire encoding, and optional Field #0 name for a
 * `@Serializable` property.
 */
@OptIn(ExperimentalSerializationApi::class)
@SerialInfo
@Target(AnnotationTarget.PROPERTY)
public annotation class OmniBufField(
    val id: Int,
    val wire: WireKind = WireKind.DEFAULT,
    val name: String = "",
)

/**
 * Configures the optional Field #0 `SchemaMeta.type_name` for a `@Serializable` class.
 */
@OptIn(ExperimentalSerializationApi::class)
@SerialInfo
@Target(AnnotationTarget.CLASS)
public annotation class OmniBufMessage(
    val name: String = "",
)
