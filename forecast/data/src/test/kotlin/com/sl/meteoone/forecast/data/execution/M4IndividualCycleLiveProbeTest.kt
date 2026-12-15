package com.sl.meteoone.forecast.data.execution

import com.sl.meteoone.core.model.ForecastCoordinate
import com.sl.meteoone.core.model.ForecastProvider
import com.sl.meteoone.core.model.ModelFamily
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class M4IndividualCycleLiveProbeTest {
    @Test
    fun publicGridRecentIndividualCycles() {
        check(System.getenv("METEOONE_M4_CYCLE_PROBE") == "1")
        val at = Instant.now()
        val day = Instant.parse("2026-12-14T00:00:00Z")
        val families = listOf(ModelFamily.ECMWF_IFS, ModelFamily.DWD_ICON, ModelFamily.NOAA_GFS)
        val requested = listOf(6L, 12L, 18L).flatMap { hour ->
            families.map { family ->
                ExactRunSourceIdentity(ForecastProvider.OPEN_METEO, family, day.plusSeconds(hour * 3600))
            }
        }
        val acquirer = ExactRunForecastAcquirer.default()
        val results = requested.chunked(6).map {
            acquirer.acquireIndividual(ForecastCoordinate(52.5, 13.4), null, "Europe/Berlin", it, at)
        }
        val forecasts = results.flatMap { it.forecasts }
        val failures = results.flatMap { it.failedSources }
        forecasts.forEach {
            println("M4_CYCLE_PROBE family=${it.origin.modelFamily} run=${it.origin.modelRun} points=${it.hourly.size}")
        }
        failures.forEach {
            println("M4_CYCLE_PROBE family=${it.modelFamily} run=${it.modelRun} failed=true")
        }
        assertEquals(requested.size, forecasts.size + failures.size)
        assertTrue(forecasts.all { it.hourly.size == 72 && !it.origin.generatedAt.isBefore(at) })
        assertEquals(emptyList(), failures)
    }
}
