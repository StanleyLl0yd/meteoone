package com.sl.meteoone.forecast.data.execution

import com.sl.meteoone.core.model.ForecastCoordinate
import com.sl.meteoone.core.model.ForecastProvider
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

class M4PublicationLiveProbeTest {
    @Test
    fun metadataAndExactArchiveOnPublicGrid() = runBlocking(Dispatchers.IO) {
        check(System.getenv("METEOONE_M4_PUBLICATION_PROBE") == "1")
        val at = Instant.now()
        val hints = OpenMeteoPublicationHints.default().latest(at)
        println("M4_PUBLICATION_PROBE hints=${hints.size} at=$at")
        val identities = hints.map { (family, run) ->
            println("M4_PUBLICATION_PROBE hint family=$family run=$run ageMinutes=${Duration.between(run, at).toMinutes()}")
            ExactRunSourceIdentity(ForecastProvider.OPEN_METEO, family, run)
        }
        assertTrue(identities.isNotEmpty())
        val result = ExactRunForecastAcquirer.default().acquireIndividual(
            ForecastCoordinate(52.5, 13.4), null, "Europe/Berlin", identities, at,
        )
        result.forecasts.forEach { forecast ->
            println("M4_PUBLICATION_PROBE acquired family=${forecast.origin.modelFamily} run=${forecast.origin.modelRun} points=${forecast.hourly.size} usableTemperature=${forecast.hourly.count { it.temperatureC != null }}")
        }
        result.failedSources.forEach {
            println("M4_PUBLICATION_PROBE failed family=${it.modelFamily} run=${it.modelRun}")
        }
        assertEquals(identities.size, result.forecasts.size + result.failedSources.size)
        assertTrue(result.forecasts.isNotEmpty())
        assertTrue(result.forecasts.all { it.hourly.size == 72 && !it.origin.generatedAt.isBefore(at) && it.hourly.any { p -> p.temperatureC != null } })
    }
}
