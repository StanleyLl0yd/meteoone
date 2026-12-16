package com.sl.meteoone.forecast.data.execution

import com.sl.meteoone.core.model.ModelFamily
import com.sl.meteoone.core.network.BoundedHttpsRequest
import com.sl.meteoone.core.network.BoundedHttpsResult
import com.sl.meteoone.core.network.BoundedHttpsTransport
import com.sl.meteoone.core.network.DefaultBoundedHttpsTransport
import com.sl.meteoone.forecast.data.openmeteo.OpenMeteoPublicationMetadata
import java.net.URI
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

class OpenMeteoPublicationHints internal constructor(
    private val transport: BoundedHttpsTransport,
) {
    // Metadata is only an acquisition hint; the exact-run response still needs full validation.
    suspend fun latest(evaluatedAt: Instant): Map<ModelFamily, Instant> = coroutineScope {
        val requests = DOMAINS.values.flatten().distinct().associateWith { domain ->
            async { fetch(domain, evaluatedAt) }
        }
        val result = mutableMapOf<ModelFamily, Instant>()
        for ((family, domains) in DOMAINS) {
            val runs = domains.map { requests.getValue(it).await() }
            val run = runs.firstOrNull()
            if (run != null && runs.all { it == run }) result[family] = run
        }
        result
    }

    private suspend fun fetch(domain: String, evaluatedAt: Instant): Instant? {
        currentCoroutineContext().ensureActive()
        return try {
            val request = BoundedHttpsRequest(
                uri = URI.create("https://api.open-meteo.com/data/$domain/static/meta.json"),
                maxResponseBytes = OpenMeteoPublicationMetadata.MAX_BYTES,
            )
            val response = transport.newCall(request).execute()
            currentCoroutineContext().ensureActive()
            if (response !is BoundedHttpsResult.Success || response.response.statusCode != 200) null
            else OpenMeteoPublicationMetadata.availableRun(response.response.body, evaluatedAt)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        } catch (_: LinkageError) {
            null
        }
    }

    companion object {
        fun default(): OpenMeteoPublicationHints = OpenMeteoPublicationHints(DefaultBoundedHttpsTransport())

        private val DOMAINS = mapOf(
            ModelFamily.ECMWF_IFS to listOf("ecmwf_ifs"),
            ModelFamily.DWD_ICON to listOf("dwd_icon_global_native"),
            ModelFamily.NOAA_GFS to listOf("ncep_gfs013", "ncep_gfs025"),
        )
    }
}
