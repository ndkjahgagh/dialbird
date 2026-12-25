package com.dialbird.app.data.config

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

internal fun JsonObject.jsonTrimmedString(key: String): String =
    (this[key] as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()

internal fun JsonObject.jsonContentOrNull(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

internal fun JsonObject.jsonNonBlankStringOrNull(key: String): String? {
    val prim = this[key] as? JsonPrimitive ?: return null
    return if (prim.isString) prim.content.takeIf { it.isNotBlank() } else null
}

internal fun JsonObject.jsonStringIgnoreCase(key: String): String {
    jsonTrimmedString(key).takeIf { it.isNotEmpty() }?.let { return it }
    for ((k, v) in this) {
        if (k.equals(key, ignoreCase = true)) {
            return (v as? JsonPrimitive)?.contentOrNull?.trim().orEmpty()
        }
    }
    return ""
}

internal fun JsonObject.jsonInt(key: String, default: Int = 0): Int =
    (this[key] as? JsonPrimitive)?.intOrNull ?: default

internal fun JsonObject.jsonIntOrNull(key: String): Int? =
    (this[key] as? JsonPrimitive)?.intOrNull

internal fun JsonObject.jsonLong(key: String, default: Long = 0L): Long =
    (this[key] as? JsonPrimitive)?.longOrNull ?: default

internal fun JsonObject.jsonLongOrNull(key: String): Long? =
    (this[key] as? JsonPrimitive)?.longOrNull

internal fun JsonObject.jsonFloatOrNull(key: String): Float? =
    (this[key] as? JsonPrimitive)?.floatOrNull

internal fun JsonObject.jsonDoubleOrNull(key: String): Double? =
    (this[key] as? JsonPrimitive)?.doubleOrNull

internal fun JsonObject.jsonBoolOrNull(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.booleanOrNull

internal fun JsonObject.jsonFlexibleBoolOrNull(key: String): Boolean? {
    val prim = this[key] as? JsonPrimitive ?: return null
    prim.booleanOrNull?.let { return it }
    return when (prim.contentOrNull?.trim()) {
        "1", "true", "TRUE" -> true
        "0", "false", "FALSE" -> false
        else -> null
    }
}
