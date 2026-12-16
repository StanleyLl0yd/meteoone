package com.sl.meteoone.forecast.data.openmeteo

import java.time.Duration
import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

object OpenMeteoPublicationMetadata {
    const val MAX_BYTES = 32_768L

    fun availableRun(payload: ByteArray, evaluatedAt: Instant): Instant? {
        if (payload.size.toLong() > MAX_BYTES) return null
        return try {
            val root = Json.parseToJsonElement(payload.toString(Charsets.UTF_8)) as? JsonObject ?: return null
            fun integer(key: String): Long? =
                (root[key] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
            val run = integer("last_run_initialisation_time") ?: return null
            val available = integer("last_run_availability_time") ?: return null
            if (integer("update_interval_seconds") != 21_600L ||
                run % 21_600L != 0L ||
                run < evaluatedAt.minus(Duration.ofHours(24)).epochSecond ||
                available < run ||
                available > evaluatedAt.minus(Duration.ofMinutes(10)).epochSecond
            ) return null
            Instant.ofEpochSecond(run)
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}
