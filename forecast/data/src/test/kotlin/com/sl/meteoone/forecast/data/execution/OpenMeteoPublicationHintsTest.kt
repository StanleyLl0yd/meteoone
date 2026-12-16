package com.sl.meteoone.forecast.data.execution

import com.sl.meteoone.core.model.ModelFamily
import com.sl.meteoone.core.network.BoundedHttpsCall
import com.sl.meteoone.core.network.BoundedHttpsResponse
import com.sl.meteoone.core.network.BoundedHttpsResult
import com.sl.meteoone.core.network.BoundedHttpsTransport
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class OpenMeteoPublicationHintsTest {
    @Test
    fun fixedMetadataPathsAndDisagreementAreIsolatedByFamily() = runBlocking {
        val now = Instant.parse("2026-12-16T04:50:00Z")
        val run = Instant.parse("2026-12-16T00:00:00Z").epochSecond
        val paths = mutableListOf<String>()
        val source = OpenMeteoPublicationHints(BoundedHttpsTransport { request ->
            assertEquals("api.open-meteo.com", request.uri.host)
            assertEquals(null, request.uri.rawQuery)
            assertEquals(32_768L, request.maxResponseBytes)
            paths += request.uri.path
            val initial = if (request.uri.path.contains("ncep_gfs025")) run - 21_600 else run
            val body = """{"last_run_initialisation_time":$initial,"last_run_availability_time":${initial + 12_678},"update_interval_seconds":21600}""".toByteArray()
            object : BoundedHttpsCall {
                override fun execute(): BoundedHttpsResult = BoundedHttpsResult.Success(
                    BoundedHttpsResponse(200, emptyMap(), body),
                )
                override fun cancel() {}
            }
        })
        val result = source.latest(now)
        assertEquals(4, paths.size)
        assertEquals(4, paths.toSet().size)
        assertTrue(paths.all { it.startsWith("/data/") && it.endsWith("/static/meta.json") })
        assertEquals(
            mapOf(ModelFamily.ECMWF_IFS to Instant.ofEpochSecond(run), ModelFamily.DWD_ICON to Instant.ofEpochSecond(run)),
            result,
        )
    }
}
