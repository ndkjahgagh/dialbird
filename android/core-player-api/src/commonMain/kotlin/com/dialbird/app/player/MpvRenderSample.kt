package com.dialbird.app.player

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/** A configured output can still lack timer support. Unknown timers must not look like a frozen frame. */
class MpvRenderSample(val token: Long?) {
    companion object {
        private const val MAX_RAW_CHARS = 128 * 1024
        private const val MAX_PASSES = 64
        private const val MAX_SAMPLES_PER_PASS = 1024
        private const val MAX_TOTAL_SAMPLES = 4096

        fun freshToken(raw: String?): Long? {
            if (raw == null || raw.length > MAX_RAW_CHARS || !raw.trimStart().startsWith('{')) return null
            return runCatching {
                val root = Json.parseToJsonElement(raw) as? JsonObject ?: return null
                val passes = root["fresh"] as? JsonArray ?: return null
                if (passes.isEmpty() || passes.size > MAX_PASSES) return null
                // Hash the rolling history across all fresh render passes because individual GPU timings
                // can repeat and pass 0 may report empty/zero timings while later passes carry measurements.
                var token = 17L
                var hasMeasurement = false
                var totalSamples = 0
                for (passElem in passes) {
                    val passObj = passElem as? JsonObject ?: return null
                    val samples = passObj["samples"] as? JsonArray ?: continue
                    if (samples.size > MAX_SAMPLES_PER_PASS) return null
                    if (samples.isEmpty()) continue
                    token = token * 31 + samples.size.toLong()
                    for (sample in samples) {
                        val prim = sample as? JsonPrimitive ?: return null
                        val ns = prim.longOrNull ?: return null
                        if (ns > 0L) hasMeasurement = true
                        token = token * 31 + ns
                        totalSamples++
                        if (totalSamples > MAX_TOTAL_SAMPLES) return null
                    }
                }
                token.takeIf { hasMeasurement && totalSamples > 0 }
            }.getOrNull()
        }
    }
}
