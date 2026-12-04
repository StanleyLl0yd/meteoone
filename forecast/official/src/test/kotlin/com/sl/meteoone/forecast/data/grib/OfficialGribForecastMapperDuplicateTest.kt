package com.sl.meteoone.forecast.data.grib

import com.sl.meteoone.core.model.ForecastLocation
import com.sl.meteoone.core.model.ForecastProvider
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class OfficialGribForecastMapperDuplicateTest {
    private val mapper = OfficialGribForecastMapper()
    private val modelRun = Instant.parse("2026-09-10T18:00:00Z")
    private val validTime = Instant.parse("2026-09-11T00:00:00Z")
    private val location = ForecastLocation(
        latitude = 48.75,
        longitude = 2.25,
        elevationMeters = 35,
        timeZoneId = "Europe/Paris",
    )

    @Test
    fun exactSemanticDuplicateIsCollapsed() {
        val precipitation = DecodedGribField(
            parameter = GribForecastParameter.PRECIPITATION_ACCUMULATION,
            value = 4.5,
            unit = GribValueUnit.KILOGRAMS_PER_SQUARE_METRE,
            validTime = validTime,
            intervalStart = modelRun,
        )

        val result = mapper.map(
            provider = ForecastProvider.NOAA_NOMADS,
            modelRun = modelRun,
            generatedAt = validTime,
            location = location,
            fields = listOf(precipitation, precipitation.copy()),
        )

        assertEquals(1, result.hourly.size)
        assertEquals(4.5, result.hourly.single().precipitationMm)
        assertEquals(modelRun, result.hourly.single().precipitationInterval?.start)
        assertEquals(validTime, result.hourly.single().precipitationInterval?.end)
    }

    @Test
    fun conflictingSemanticDuplicateStillFailsClosed() {
        val precipitation = DecodedGribField(
            parameter = GribForecastParameter.PRECIPITATION_ACCUMULATION,
            value = 4.5,
            unit = GribValueUnit.KILOGRAMS_PER_SQUARE_METRE,
            validTime = validTime,
            intervalStart = modelRun,
        )

        assertFailsWith<IllegalArgumentException> {
            mapper.map(
                provider = ForecastProvider.NOAA_NOMADS,
                modelRun = modelRun,
                generatedAt = validTime,
                location = location,
                fields = listOf(precipitation, precipitation.copy(value = 4.6)),
            )
        }
    }

    @Test
    fun noaaSelectsShortestExplicitAccumulationRegardlessOfOrder() {
        val run = Instant.parse("2026-12-03T06:00:00Z")
        listOf(11L, 12L).forEach { lead ->
            val end = run.plusSeconds(lead * 3600)
            val cumulative = DecodedGribField(
                parameter = GribForecastParameter.PRECIPITATION_ACCUMULATION,
                value = 8.0,
                unit = GribValueUnit.KILOGRAMS_PER_SQUARE_METRE,
                validTime = end,
                intervalStart = run,
            )
            val reset = cumulative.copy(value = 3.0, intervalStart = run.plusSeconds(6 * 3600))
            listOf(listOf(cumulative, reset), listOf(reset, cumulative, reset.copy())).forEach { fields ->
                val result = mapper.map(ForecastProvider.NOAA_NOMADS, run, end, location, fields)
                    .hourly.single()
                assertEquals(3.0, result.precipitationMm)
                assertEquals(reset.intervalStart, result.precipitationInterval?.start)
                assertEquals(end, result.precipitationInterval?.end)
            }
        }
    }

    @Test
    fun noaaStillRejectsConflictingLongerIntervalAndInvalidDiscardedField() {
        val cumulative = DecodedGribField(
            parameter = GribForecastParameter.PRECIPITATION_ACCUMULATION,
            value = 4.5,
            unit = GribValueUnit.KILOGRAMS_PER_SQUARE_METRE,
            validTime = validTime,
            intervalStart = modelRun,
        )
        val reset = cumulative.copy(value = 2.0, intervalStart = modelRun.plusSeconds(3600))
        listOf(
            listOf(cumulative, cumulative.copy(value = 4.6), reset),
            listOf(cumulative.copy(value = -1.0), reset),
            listOf(cumulative.copy(intervalStart = null), reset),
        ).forEach { fields ->
            assertFailsWith<IllegalArgumentException> {
                mapper.map(ForecastProvider.NOAA_NOMADS, modelRun, validTime, location, fields)
            }
        }
    }

    @Test
    fun otherProvidersAndNonPrecipitationDuplicatesRemainRejected() {
        val cumulative = DecodedGribField(
            parameter = GribForecastParameter.PRECIPITATION_ACCUMULATION,
            value = 4.5,
            unit = GribValueUnit.KILOGRAMS_PER_SQUARE_METRE,
            validTime = validTime,
            intervalStart = modelRun,
        )
        val reset = cumulative.copy(value = 2.0, intervalStart = modelRun.plusSeconds(3600))
        listOf(ForecastProvider.ECMWF_OPEN_DATA, ForecastProvider.DWD_OPEN_DATA).forEach { provider ->
            assertFailsWith<IllegalArgumentException> {
                mapper.map(provider, modelRun, validTime, location, listOf(cumulative, reset))
            }
        }
        val temperature = DecodedGribField(
            parameter = GribForecastParameter.TEMPERATURE_2M,
            value = 280.0,
            unit = GribValueUnit.KELVIN,
            validTime = validTime,
        )
        assertFailsWith<IllegalArgumentException> {
            mapper.map(ForecastProvider.NOAA_NOMADS, modelRun, validTime, location,
                listOf(temperature, temperature.copy(value = 281.0)))
        }
    }
}
