package com.sl.meteoone.forecast.repository

import com.sl.meteoone.core.database.ForecastVerificationHistoryStore
import com.sl.meteoone.core.model.ForecastCoordinate
import com.sl.meteoone.core.model.ForecastProvider
import com.sl.meteoone.core.model.ModelFamily
import com.sl.meteoone.core.model.SourceForecast
import java.time.Duration
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal class M4DeliveredRunArchive(
    private val historyStore: ForecastVerificationHistoryStore,
) {
    // The historical Single Runs path writes only OPEN_METEO identities. Current
    // official captures never extend an earlier identity with a later capture time.
    suspend fun capture(
        coordinate: ForecastCoordinate,
        forecasts: List<SourceForecast>,
        capturedAt: Instant,
    ): ForecastM4DeliveredRunResults = try {
        val candidates = forecasts.mapNotNull { forecast ->
            val run = forecast.origin.modelRun ?: return@mapNotNull null
            val family = when (forecast.origin.provider) {
                ForecastProvider.NOAA_NOMADS -> ModelFamily.NOAA_GFS
                ForecastProvider.ECMWF_OPEN_DATA -> ModelFamily.ECMWF_IFS
                ForecastProvider.DWD_OPEN_DATA -> ModelFamily.DWD_ICON
                else -> return@mapNotNull null
            }
            if (forecast.origin.modelFamily != family ||
                forecast.location.latitude != coordinate.latitude ||
                forecast.location.longitude != coordinate.longitude ||
                run.isAfter(forecast.origin.generatedAt) ||
                forecast.origin.generatedAt.isAfter(capturedAt)
            ) return@mapNotNull null
            val prospective = forecast.hourly.filter { point ->
                point.time.isAfter(capturedAt) && Duration.between(run, point.time) <= Duration.ofHours(72)
            }
            if (prospective.isEmpty()) return@mapNotNull null
            forecast.copy(
                origin = forecast.origin.copy(generatedAt = capturedAt),
                hourly = prospective,
            )
        }
        val ineligible = forecasts.size - candidates.size
        if (candidates.isEmpty()) {
            ForecastM4DeliveredRunResults(ineligible = ineligible)
        } else {
            currentCoroutineContext().ensureActive()
            val existing = historyStore.readSince(coordinate, candidates.minOf { requireNotNull(it.origin.modelRun) })
                .mapTo(hashSetOf()) { Triple(it.provider, it.modelFamily, it.modelRun) }
            val fresh = candidates.filter { forecast ->
                Triple(forecast.origin.provider, forecast.origin.modelFamily, requireNotNull(forecast.origin.modelRun)) !in existing
            }
            currentCoroutineContext().ensureActive()
            val inserted = if (fresh.isEmpty()) 0 else historyStore.archive(coordinate, fresh).insertedRuns
            ForecastM4DeliveredRunResults(
                inserted = inserted,
                retained = candidates.size - fresh.size,
                ineligible = ineligible,
            )
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        ForecastM4DeliveredRunResults(failed = true)
    } catch (_: LinkageError) {
        ForecastM4DeliveredRunResults(failed = true)
    }
}
