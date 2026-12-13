package com.dialbird.app.player

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** A configured output can still lack timer support. Unknown timers must not look like a frozen frame. */
class MpvRenderSample(val token: Long?) {
    companion object {
        fun freshToken(raw: String?): Long? {
            if (raw == null || raw.length > 128 * 1024 || !raw.trimStart().startsWith('{')) return null
            return runCatching {
                val passes = Json.parseToJsonElement(raw).jsonObject["fresh"]?.jsonArray ?: return null
                val samples = passes.firstOrNull()?.jsonObject?.get("samples")?.jsonArray ?: return null
                if (samples.size !in 1..1024) return null
                // Hash the rolling history because individual GPU timings can repeat. Ignore OSD redraws.
                var token = samples.size.toLong()
                var hasMeasurement = false
                for (sample in samples) {
                    val ns = sample.jsonPrimitive.longOrNull ?: return null
                    if (ns > 0L) hasMeasurement = true
                    token = token * 31 + ns
                }
                token.takeIf { hasMeasurement }
            }.getOrNull()
        }
    }
}
