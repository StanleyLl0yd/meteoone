package com.sl.meteoone.forecast.repository

import android.app.Activity
import android.app.Instrumentation
import android.os.Build
import android.os.Bundle
import android.os.Process
import com.sl.meteoone.core.model.ForecastCoordinate
import com.sl.meteoone.core.model.FusedForecast
import com.sl.meteoone.core.model.HourlyWeatherPoint
import com.sl.meteoone.core.model.ModelFamily
import com.sl.meteoone.forecast.domain.ForecastFusionEngine
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject

class ProspectiveCampaignCaptureInstrumentation : Instrumentation() {
    private data class Grid(val id: String, val coordinate: ForecastCoordinate, val zone: String, val station: String)

    private var requestedSlot: String? = null

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        requestedSlot = arguments?.getString("slot_date")
        start()
    }

    override fun onStart() {
        val result = Bundle()
        try {
            check(Build.VERSION.SDK_INT == 33 && Process.is64Bit())
            check(Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a")
            val grids = listOf(
                Grid("berlin_public", ForecastCoordinate(52.5, 13.4), "Europe/Berlin", "GMI0000EDDI"),
                Grid("reykjavik_public", ForecastCoordinate(64.1, -21.9), "Atlantic/Reykjavik", "ICM00004838"),
                Grid("chicago_public", ForecastCoordinate(41.9, -87.6), "America/Chicago", "USL000OKSI2"),
                Grid("omsk_public", ForecastCoordinate(55.0, 73.3), "Asia/Omsk", "RSI0000UNOO"),
            )
            val now = Instant.now().atOffset(ZoneOffset.UTC)
            val slot = requestedSlot?.let(LocalDate::parse)
            if (slot != null) {
                check(slot == now.toLocalDate() && now.hour in 8..11)
            }
            val repository = ForecastRepository.android(targetContext)
            val records = JSONArray()
            runBlocking {
                for (grid in grids) {
                    result.putString("stage", grid.id)
                    records.put(captureGrid(repository, grid))
                }
            }
            // Probe artifacts are never admissible as campaign evidence.
            val capture = JSONObject().put("schema", 1)
                .put("capture_kind", if (slot == null) "prospective_public_grid_campaign_probe"
                    else "prospective_public_grid_campaign")
                .put("slot_date", (slot ?: now.toLocalDate()).toString())
                .put("records", records)
            val out = File(targetContext.filesDir, "prospective-capture.json")
            check(!out.exists())
            out.writeText(capture.toString())
            result.putString("evidence", "PROSPECTIVE_CAPTURE=PASS grids=${records.length()} bytes=${out.length()}")
            finish(Activity.RESULT_OK, result)
        } catch (error: Throwable) {
            result.putString("evidence", "PROSPECTIVE_CAPTURE=FAIL ${error.javaClass.simpleName}")
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    private suspend fun captureGrid(repository: ForecastRepository, grid: Grid): JSONObject = coroutineScope {
        val observed = linkedMapOf<Long, ForecastCacheState>()
        val ready = CompletableDeferred<Unit>()
        fun remember(state: ForecastCacheState?) {
            if (state == null) return
            val sequence = requireNotNull(state.publicationSequence)
            val previous = observed.putIfAbsent(sequence, state)
            if (previous != null) {
                check(previous.forecast == state.forecast &&
                    previous.sourceForecasts == state.sourceForecasts &&
                    previous.failedSources == state.failedSources &&
                    previous.publishedAt == state.publishedAt &&
                    previous.preliminary == state.preliminary)
            }
        }
        val observer = launch(start = CoroutineStart.UNDISPATCHED) {
            repository.observe(grid.coordinate).collect { state ->
                if (!ready.isCompleted) {
                    check(state == null) // This isolated probe must not reuse a prior cache.
                    ready.complete(Unit)
                } else {
                    remember(state)
                }
            }
        }
        val outcome: String
        try {
            withTimeout(5_000) { ready.await() }
            val receipt = repository.refreshWithReceipt(grid.coordinate, null, grid.zone)
            outcome = when (receipt.outcome) {
                ForecastRefreshResult.Updated -> "UPDATED"
                ForecastRefreshResult.UpdatedWithDegradation -> "UPDATED_WITH_DEGRADATION"
                ForecastRefreshResult.Unavailable -> "UNAVAILABLE"
                ForecastRefreshResult.Failed -> "FAILED"
            }
            if (receipt.outcome == ForecastRefreshResult.Updated ||
                receipt.outcome == ForecastRefreshResult.UpdatedWithDegradation) {
                val finalSequence = requireNotNull(receipt.publicationSequence)
                val final = withTimeout(5_000) {
                    checkNotNull(repository.observe(grid.coordinate).first {
                        it?.publicationSequence == finalSequence
                    })
                }
                check(!final.preliminary && final.forecast.generatedAt == receipt.generatedAt)
                remember(final)
                check(observed.values.count { !it.preliminary } == 1)
            } else {
                // Preserve real previews, but do not claim a receipt-verified final.
                remember(withTimeout(5_000) { repository.observe(grid.coordinate).first() })
                check(observed.values.none { !it.preliminary })
            }
        } finally {
            observer.cancelAndJoin()
        }
        val revisions = observed.values.sortedBy { requireNotNull(it.publicationSequence) }
        val publications = JSONArray(revisions.map(::publication))
        JSONObject()
            .put("id", grid.id)
            .put("latitude", grid.coordinate.latitude)
            .put("longitude", grid.coordinate.longitude)
            .put("time_zone", grid.zone)
            .put("station_id", grid.station)
            .put("outcome", outcome)
            .put("publications", publications)
    }

    private fun publication(state: ForecastCacheState): JSONObject {
        val actual = state.forecast
        val inputs = state.sourceForecasts
        val issued = requireNotNull(state.publishedAt)
        check(actual.hourly.size == 72 && inputs.isNotEmpty())
        check(inputs.all {
            it.location == actual.location && !it.origin.generatedAt.isAfter(issued)
        })
        val equal = ForecastFusionEngine()
        val baseline = equal.fuse(inputs)
        check(baseline.hourly.map { it.weather.time } == actual.hourly.map { it.weather.time })
        val variants = JSONObject()
            .put("delivered", forecast(actual))
            .put("equal", forecast(baseline))
        for (family in listOf(ModelFamily.ECMWF_IFS, ModelFamily.DWD_ICON, ModelFamily.NOAA_GFS)) {
            val sources = inputs.filter { it.origin.modelFamily == family }
            variants.put(family.name, if (sources.isEmpty()) JSONObject.NULL else forecast(equal.fuse(sources)))
        }
        val sourceRecords = JSONArray(inputs.map { source ->
            JSONObject()
                .put("provider", source.origin.provider.name)
                .put("model_family", source.origin.modelFamily.name)
                .put("model_run", source.origin.modelRun?.toString() ?: JSONObject.NULL)
                .put("generated_at", source.origin.generatedAt.toString())
                .put("hourly", JSONArray(source.hourly.map(::point)))
        })
        return JSONObject()
            .put("publication_sequence", requireNotNull(state.publicationSequence))
            .put("preliminary", state.preliminary)
            .put("published_at", issued.toString())
            .put("generated_at", actual.generatedAt.toString())
            .put("source_forecasts", sourceRecords)
            .put("failed_sources", JSONArray(state.failedSources.map { "${it.provider.name}/${it.modelFamily.name}" }))
            .put("variants", variants)
    }

    private fun forecast(value: FusedForecast): JSONArray =
        JSONArray(value.hourly.map { point(it.weather) })

    private fun point(value: HourlyWeatherPoint): JSONObject = JSONObject()
        .put("valid_at", value.time.toString())
        .put("temperature_c", value.temperatureC ?: JSONObject.NULL)
        .put("pressure_hpa", value.pressureSeaLevelHpa ?: JSONObject.NULL)
        .put("wind_speed_mps", value.windSpeedMps ?: JSONObject.NULL)
        .put("wind_direction_degrees", value.windDirectionDegrees ?: JSONObject.NULL)
        .put("precipitation_mm", value.precipitationMm ?: JSONObject.NULL)
        .put("precipitation_start", value.precipitationInterval?.start?.toString() ?: JSONObject.NULL)
        .put("precipitation_end", value.precipitationInterval?.end?.toString() ?: JSONObject.NULL)
}
