package com.sl.meteoone.forecast.data.execution

import com.sl.meteoone.core.model.ForecastCoordinate
import com.sl.meteoone.core.model.ForecastLocation
import com.sl.meteoone.core.network.DefaultBoundedHttpsTransport
import com.sl.meteoone.forecast.data.openmeteo.OpenMeteoModel
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

class M4IndividualCycleLiveProbeTest {
    @Test
    fun publicGridRecentIndividualCycles() {
        check(System.getenv("METEOONE_M4_CYCLE_PROBE") == "1")
        val coordinate = ForecastCoordinate(52.5, 13.4)
        val location = ForecastLocation(52.5, 13.4, null, "Europe/Berlin")
        val run = Instant.parse("2026-12-14T12:00:00Z")
        val source = HttpExactRunSource(DefaultBoundedHttpsTransport())
        try {
            val result = source.fetch(OpenMeteoModel.DWD_ICON_GLOBAL, coordinate, location, run, Instant.now())
            println("M4_CYCLE_PROBE family=DWD_ICON run=$run points=${result.hourly.size}")
            assertEquals(72, result.hourly.size)
            assertEquals(run, result.origin.modelRun)
        } catch (failure: Exception) {
            // Fixed public grid, production transport/mapper only. Do not dump payloads or stack traces.
            println("M4_CYCLE_PROBE family=DWD_ICON run=$run failure=${failure.javaClass.simpleName} reason=${failure.message?.take(160)}")
            throw AssertionError("Targeted DWD archive probe failed")
        }
    }
}
