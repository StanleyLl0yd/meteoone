package com.sl.meteoone.forecast.data.execution

import android.content.Context
import com.sl.meteoone.core.model.ForecastCoordinate
import com.sl.meteoone.core.model.ForecastLocation
import com.sl.meteoone.core.model.ForecastProvider
import com.sl.meteoone.core.model.ModelFamily
import com.sl.meteoone.core.model.SourceForecast
import com.sl.meteoone.core.network.BoundedHttpsFailureReason
import com.sl.meteoone.core.network.BoundedHttpsIoKind
import com.sl.meteoone.core.network.BoundedHttpsResult
import com.sl.meteoone.core.network.BoundedHttpsTransport
import com.sl.meteoone.core.network.DefaultBoundedHttpsTransport
import com.sl.meteoone.forecast.data.dwd.DwdIconField
import com.sl.meteoone.forecast.data.dwd.DwdIconGridGeometryPlanner
import com.sl.meteoone.forecast.data.dwd.DwdIconRequestPlanner
import com.sl.meteoone.forecast.data.ecmwf.EcmwfIfsFieldSelector
import com.sl.meteoone.forecast.data.ecmwf.EcmwfIfsRequestPlanner
import com.sl.meteoone.forecast.data.ecmwf.EcmwfSurfaceField
import com.sl.meteoone.forecast.data.grib.AndroidEcCodesNativeSession
import com.sl.meteoone.forecast.data.grib.EcCodesGribFieldDecoder
import com.sl.meteoone.forecast.data.grib.GribDecodeRequest
import com.sl.meteoone.forecast.data.grib.GribFieldDecoder
import com.sl.meteoone.forecast.data.grib.OfficialGribForecastMapper
import com.sl.meteoone.forecast.data.grib.RunScopedDwdIconGridGeometryProvider
import com.sl.meteoone.forecast.data.noaa.NoaaGfsRequestPlanner
import com.sl.meteoone.forecast.data.openmeteo.OpenMeteoForecastMapper
import com.sl.meteoone.forecast.data.openmeteo.OpenMeteoForecastRequestPlanner
import com.sl.meteoone.forecast.data.openmeteo.OpenMeteoModel
import com.sl.meteoone.forecast.data.transport.ForecastHttpAdapter
import com.sl.meteoone.forecast.data.transport.ForecastTransportFailure
import com.sl.meteoone.forecast.data.transport.requireBody
import com.sl.meteoone.forecast.domain.ForecastDiagnosticProbe
import com.sl.meteoone.forecast.domain.ForecastDiagnosticFailure
import com.sl.meteoone.forecast.domain.ForecastDiagnosticFailureReason
import com.sl.meteoone.forecast.domain.ForecastDiagnosticStage
import com.sl.meteoone.forecast.domain.NoOpForecastDiagnosticProbe
import com.sl.meteoone.forecast.domain.FORECAST_HORIZON_HOURS
import com.sl.meteoone.forecast.domain.FORECAST_HOURLY_CADENCE
import com.sl.meteoone.forecast.domain.ForecastFusionEngine
import com.sl.meteoone.forecast.domain.ForecastOfficialRunPolicy
import com.sl.meteoone.forecast.domain.ForecastOrchestrationResult
import com.sl.meteoone.forecast.domain.ForecastSourceIdentity
import com.sl.meteoone.forecast.domain.ForecastSourceOrchestrator
import com.sl.meteoone.forecast.domain.ForecastSourceResult
import com.sl.meteoone.forecast.verification.VerificationForecastModelWeightProvider
import com.sl.meteoone.forecast.verification.VerificationWeightSampleSource
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull

private const val DWD_PREVIOUS_CYCLE_LIMIT = 2
private const val DWD_CYCLE_HOURS = 6

internal interface ForecastSourceExecutor {
    fun openMeteo(
        model: OpenMeteoModel,
        coordinate: ForecastCoordinate,
        location: ForecastLocation,
        generatedAt: Instant,
    ): SourceForecast

    fun noaa(
        modelRun: Instant,
        forecastHour: Int,
        coordinate: ForecastCoordinate,
        location: ForecastLocation,
        generatedAt: Instant,
    ): SourceForecast

    fun ecmwf(
        modelRun: Instant,
        forecastHour: Int,
        coordinate: ForecastCoordinate,
        location: ForecastLocation,
        generatedAt: Instant,
    ): SourceForecast

    fun dwd(
        modelRun: Instant,
        forecastHour: Int,
        coordinate: ForecastCoordinate,
        location: ForecastLocation,
        generatedAt: Instant,
    ): SourceForecast
}

internal class ProductionForecastSourceExecutor(
    private val httpAdapter: ForecastHttpAdapter,
    gribDecoder: GribFieldDecoder,
    private val openMeteoMapper: OpenMeteoForecastMapper = OpenMeteoForecastMapper(),
    private val officialMapper: OfficialGribForecastMapper = OfficialGribForecastMapper(),
    private val diagnostics: ForecastDiagnosticProbe = NoOpForecastDiagnosticProbe,
) : ForecastSourceExecutor {
    // Network calls may overlap. Only one decode may enter the shared session.
    private val decoder = GribFieldDecoder { request ->
        synchronized(gribDecoder) { gribDecoder.decode(request) }
    }

    override fun openMeteo(
        model: OpenMeteoModel,
        coordinate: ForecastCoordinate,
        location: ForecastLocation,
        generatedAt: Instant,
    ): SourceForecast {
        val provider = ForecastProvider.OPEN_METEO
        val family = model.modelFamily
        val request = stage(provider, family, ForecastDiagnosticStage.REQUEST_PLAN) {
            OpenMeteoForecastRequestPlanner.plan(model, coordinate, generatedAt)
        }
        val payload = stage(provider, family, ForecastDiagnosticStage.FORECAST_DOWNLOAD) {
            httpAdapter.newOrdinaryCall(request).requireBody("Open-Meteo ${model.apiId}")
        }
        return stage(provider, family, ForecastDiagnosticStage.FORECAST_MAPPING) {
            openMeteoMapper.map(request, generatedAt, location, payload.toString(Charsets.UTF_8))
        }
    }

    override fun noaa(
        modelRun: Instant,
        forecastHour: Int,
        coordinate: ForecastCoordinate,
        location: ForecastLocation,
        generatedAt: Instant,
    ): SourceForecast {
        val provider = ForecastProvider.NOAA_NOMADS
        val family = ModelFamily.NOAA_GFS
        val plan = stage(provider, family, ForecastDiagnosticStage.REQUEST_PLAN) {
            NoaaGfsRequestPlanner.plan(modelRun, coordinate, forecastHour)
        }
        val payload = stage(provider, family, ForecastDiagnosticStage.FORECAST_DOWNLOAD) {
            httpAdapter.newOrdinaryCall(plan.request).requireBody("NOAA GFS")
        }
        val fields = stage(provider, family, ForecastDiagnosticStage.GRIB_DECODE) {
            decoder.decode(GribDecodeRequest.noaa(payload, plan))
        }
        return stage(provider, family, ForecastDiagnosticStage.FORECAST_MAPPING) {
            officialMapper.map(plan.provider, plan.modelRun, generatedAt, location, fields)
        }
    }

    override fun ecmwf(
        modelRun: Instant,
        forecastHour: Int,
        coordinate: ForecastCoordinate,
        location: ForecastLocation,
        generatedAt: Instant,
    ): SourceForecast {
        val provider = ForecastProvider.ECMWF_OPEN_DATA
        val family = ModelFamily.ECMWF_IFS
        val plan = stage(provider, family, ForecastDiagnosticStage.REQUEST_PLAN) {
            EcmwfIfsRequestPlanner.plan(modelRun, forecastHour)
        }
        val index = stage(provider, family, ForecastDiagnosticStage.ECMWF_INDEX_DOWNLOAD) {
            httpAdapter.newOrdinaryCall(plan.indexRequest).requireBody("ECMWF IFS index").toString(Charsets.UTF_8)
        }
        val rangePlan = stage(provider, family, ForecastDiagnosticStage.ECMWF_INDEX_SELECTION) {
            EcmwfIfsFieldSelector.select(
                indexContent = index,
                plan = plan,
                fields = setOf(EcmwfSurfaceField.TEMPERATURE_2M),
            ).single()
        }
        val payload = stage(provider, family, ForecastDiagnosticStage.ECMWF_RANGE_DOWNLOAD) {
            httpAdapter.newFieldRangeCall(rangePlan).requireBody("ECMWF IFS field")
        }
        val fields = stage(provider, family, ForecastDiagnosticStage.GRIB_DECODE) {
            decoder.decode(GribDecodeRequest.ecmwf(payload, rangePlan, coordinate))
        }
        return stage(provider, family, ForecastDiagnosticStage.FORECAST_MAPPING) {
            officialMapper.map(plan.provider, plan.modelRun, generatedAt, location, fields)
        }
    }

    override fun dwd(
        modelRun: Instant,
        forecastHour: Int,
        coordinate: ForecastCoordinate,
        location: ForecastLocation,
        generatedAt: Instant,
    ): SourceForecast {
        val provider = ForecastProvider.DWD_OPEN_DATA
        val family = ModelFamily.DWD_ICON
        val plan = stage(provider, family, ForecastDiagnosticStage.REQUEST_PLAN) {
            DwdIconRequestPlanner.plan(modelRun, forecastHour, DwdIconField.TEMPERATURE_2M)
        }
        val payload = stage(provider, family, ForecastDiagnosticStage.FORECAST_DOWNLOAD) {
            httpAdapter.newOrdinaryCall(plan.request).requireBody("DWD ICON field")
        }
        val fields = stage(provider, family, ForecastDiagnosticStage.GRIB_DECODE) {
            decoder.decode(
                GribDecodeRequest.dwd(
                    payload = payload,
                    plan = plan,
                    coordinate = coordinate,
                    geometryPlan = DwdIconGridGeometryPlanner.plan(modelRun),
                ),
            )
        }
        return stage(provider, family, ForecastDiagnosticStage.FORECAST_MAPPING) {
            officialMapper.map(plan.provider, plan.modelRun, generatedAt, location, fields)
        }
    }

    private inline fun <T> stage(
        provider: ForecastProvider,
        family: ModelFamily,
        stage: ForecastDiagnosticStage,
        block: () -> T,
    ): T = diagnosticStage(diagnostics, provider, family, stage, block)
}

private fun BoundedHttpsResult.Failure.toDiagnostic(stage: ForecastDiagnosticStage): ForecastDiagnosticFailure {
    val reason = if (httpStatus != null) {
        ForecastDiagnosticFailureReason.HTTP_STATUS
    } else {
        when (reason) {
            BoundedHttpsFailureReason.CANCELLED -> ForecastDiagnosticFailureReason.CANCELLED
            BoundedHttpsFailureReason.IO -> when (ioKind) {
                BoundedHttpsIoKind.DNS -> ForecastDiagnosticFailureReason.IO_DNS
                BoundedHttpsIoKind.CONNECTION -> ForecastDiagnosticFailureReason.IO_CONNECTION
                BoundedHttpsIoKind.TIMEOUT_OR_INTERRUPTED -> ForecastDiagnosticFailureReason.IO_TIMEOUT_OR_INTERRUPTED
                BoundedHttpsIoKind.TLS -> ForecastDiagnosticFailureReason.IO_TLS
                BoundedHttpsIoKind.PROTOCOL -> ForecastDiagnosticFailureReason.IO_PROTOCOL
                null -> ForecastDiagnosticFailureReason.IO
            }
            BoundedHttpsFailureReason.RESPONSE_TOO_LARGE -> ForecastDiagnosticFailureReason.RESPONSE_TOO_LARGE
            BoundedHttpsFailureReason.INVALID_RESPONSE -> ForecastDiagnosticFailureReason.INVALID_RESPONSE
        }
    }
    return ForecastDiagnosticFailure(stage, reason, httpStatus)
}

private inline fun <T> diagnosticStage(
    diagnostics: ForecastDiagnosticProbe,
    provider: ForecastProvider,
    family: ModelFamily,
    stage: ForecastDiagnosticStage,
    block: () -> T,
): T = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (failure: ForecastTransportFailure) {
    diagnostics.sourceFailure(provider, family, failure.failure.toDiagnostic(stage))
    throw failure
} catch (error: IllegalArgumentException) {
    diagnostics.sourceFailure(provider, family, ForecastDiagnosticFailure(stage, ForecastDiagnosticFailureReason.INVALID_DATA))
    throw error
} catch (error: Exception) {
    diagnostics.sourceFailure(provider, family, ForecastDiagnosticFailure(stage, ForecastDiagnosticFailureReason.UNEXPECTED))
    throw error
} catch (error: LinkageError) {
    diagnostics.sourceFailure(provider, family, ForecastDiagnosticFailure(stage, ForecastDiagnosticFailureReason.NATIVE_LINKAGE))
    throw error
}

internal fun productionForecastSourceExecutor(
    context: Context,
    transport: BoundedHttpsTransport,
    diagnostics: ForecastDiagnosticProbe = NoOpForecastDiagnosticProbe,
): ForecastSourceExecutor {
    val httpAdapter = ForecastHttpAdapter(transport)
    val nativeSession = AndroidEcCodesNativeSession(context.applicationContext)
    val geometryProvider = RunScopedDwdIconGridGeometryProvider(
        httpAdapter = httpAdapter,
        nativeSession = nativeSession,
    )
    return ProductionForecastSourceExecutor(
        httpAdapter = httpAdapter,
        gribDecoder = EcCodesGribFieldDecoder(
            nativeSession = nativeSession,
            dwdGeometryProvider = { plan ->
                diagnosticStage(
                    diagnostics, ForecastProvider.DWD_OPEN_DATA, ModelFamily.DWD_ICON,
                    ForecastDiagnosticStage.DWD_GEOMETRY,
                ) { geometryProvider.geometryFor(plan) }
            },
            onNativeDecodeSuccess = { context ->
                diagnostics.nativeDecodeSucceeded(
                    when (context) {
                        is com.sl.meteoone.forecast.data.grib.OfficialGribDecodeContext.Noaa ->
                            ForecastProvider.NOAA_NOMADS
                        is com.sl.meteoone.forecast.data.grib.OfficialGribDecodeContext.Ecmwf ->
                            ForecastProvider.ECMWF_OPEN_DATA
                        is com.sl.meteoone.forecast.data.grib.OfficialGribDecodeContext.Dwd ->
                            ForecastProvider.DWD_OPEN_DATA
                    },
                )
            },
        ),
        diagnostics = diagnostics,
    )
}

internal fun verificationWeightedM1ForecastEngine(
    sourceExecutor: ForecastSourceExecutor,
    sampleSource: VerificationWeightSampleSource,
    diagnostics: ForecastDiagnosticProbe = NoOpForecastDiagnosticProbe,
): M1ForecastEngine =
    M1ForecastEngine(
        sourceExecutor = sourceExecutor,
        orchestrator = ForecastSourceOrchestrator(
            fusionEngine = ForecastFusionEngine(
                weightProvider = VerificationForecastModelWeightProvider(sampleSource, diagnostics = diagnostics),
            ),
        ),
        diagnostics = diagnostics,
    )

class M1ForecastEngine internal constructor(
    private val sourceExecutor: ForecastSourceExecutor,
    private val orchestrator: ForecastSourceOrchestrator = ForecastSourceOrchestrator(),
    private val diagnostics: ForecastDiagnosticProbe = NoOpForecastDiagnosticProbe,
    private val sourceDeadlineMillis: (ForecastProvider, ModelFamily) -> Long = { provider, _ ->
        if (provider == ForecastProvider.OPEN_METEO) 45_000L else 120_000L
    },
) {
    /**
     * Executes bounded network work synchronously. Android callers must invoke this off the main thread.
     *
     * [coordinate] is already privacy-normalized by `:core:location`; raw latitude/longitude values do
     * not cross this public data-layer boundary. The canonical [ForecastLocation] retained in source
     * forecasts is constructed from that coordinate and the supplied non-coordinate metadata.
     */
    fun forecast(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        timeZoneId: String,
        generatedAt: Instant = Instant.now(),
    ): M1ForecastEngineResult = forecast(
        location = ForecastLocation(
            latitude = coordinate.latitude,
            longitude = coordinate.longitude,
            elevationMeters = elevationMeters,
            timeZoneId = timeZoneId,
        ),
        generatedAt = generatedAt,
    )

    internal fun forecast(
        location: ForecastLocation,
        generatedAt: Instant,
    ): M1ForecastEngineResult =
        combine(planAttempts(location, generatedAt).map { execute(it) })

    /**
     * Acquires independent forecast data before returning a deferred fusion step.
     * The caller may prepare verification evidence concurrently; fusion must be
     * invoked only after that evidence is ready. Native decodes remain sequential.
     * An optional progress consumer receives deferred, canonical partial fusion steps;
     * a step is offered only after a full-horizon baseline is present.
     */
    suspend fun prepareForecast(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        timeZoneId: String,
        generatedAt: Instant,
        onPartial: (suspend (() -> M1ForecastEngineResult) -> Unit)? = null,
    ): () -> M1ForecastEngineResult = coroutineScope {
        val location = ForecastLocation(
            latitude = coordinate.latitude,
            longitude = coordinate.longitude,
            elevationMeters = elevationMeters,
            timeZoneId = timeZoneId,
        )
        val attempts = planAttempts(location, generatedAt)
        val started = System.nanoTime()
        val completions = Channel<ForecastSourceResult>(attempts.size)
        val (normalized, official) = attempts.partition { it.provider == ForecastProvider.OPEN_METEO }
        val acquisitionScope = this
        fun worker(next: () -> SourceAttempt?) = launch(Dispatchers.IO) {
            try {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val source = next() ?: break
                    val result = executeBounded(source, started)
                    currentCoroutineContext().ensureActive()
                    completions.send(result)
                }
            } catch (cancelled: CancellationException) {
                acquisitionScope.cancel(cancelled)
                throw cancelled
            }
        }
        val proxy = ArrayDeque(normalized)
        worker { proxy.removeFirstOrNull() }
        val queue = java.util.concurrent.ConcurrentLinkedQueue(official)
        repeat(minOf(2, official.size)) { worker { queue.poll() } }
        val byIdentity = mutableMapOf<ForecastSourceIdentity, ForecastSourceResult>()
        var lastIdentities = emptySet<ForecastSourceIdentity>()
        repeat(attempts.size) {
            val result = completions.receive()
            byIdentity[result.identity] = result
            if (onPartial != null && byIdentity.size < attempts.size) {
                val partial = attempts.mapNotNull { byIdentity[ForecastSourceIdentity(it.provider, it.family)] }
                val successful = partial.filterIsInstance<ForecastSourceResult.Success>()
                val baseline = successful.firstOrNull { it.identity.provider == ForecastProvider.OPEN_METEO }?.forecast
                val identities = successful.map { it.identity }.toSet()
                if (baseline != null && isFullHorizon(baseline) && identities != lastIdentities) {
                    lastIdentities = identities
                    currentCoroutineContext().ensureActive()
                    onPartial { combine(partial) }
                }
            }
        }
        val results = attempts.map { byIdentity.getValue(ForecastSourceIdentity(it.provider, it.family)) }
        val combinePrepared: () -> M1ForecastEngineResult = { combine(results) }
        combinePrepared
    }

    private data class SourceAttempt(
        val provider: ForecastProvider,
        val family: ModelFamily,
        val fetch: () -> SourceForecast,
    )

    private suspend fun executeBounded(source: SourceAttempt, acquisitionStarted: Long): ForecastSourceResult {
        val started = System.nanoTime()
        val limit = sourceDeadlineMillis(source.provider, source.family)
        require(limit > 0)
        val acquired = withTimeoutOrNull(limit) {
            val result = if (source.provider == ForecastProvider.OPEN_METEO) {
                runInterruptible { attempt(source.provider, source.family, source.fetch) }
            } else {
                // Native work is not interrupted; discard a late result at its safe boundary.
                attempt(source.provider, source.family, source.fetch)
            }
            currentCoroutineContext().ensureActive()
            result
        }
        currentCoroutineContext().ensureActive()
        val elapsed = (System.nanoTime() - started) / 1_000_000L
        val result = if (acquired == null || elapsed >= limit) {
            diagnostics.sourceFailure(source.provider, source.family, ForecastDiagnosticFailure(
                ForecastDiagnosticStage.SOURCE_EXECUTION, ForecastDiagnosticFailureReason.IO_TIMEOUT_OR_INTERRUPTED,
            ))
            ForecastSourceResult.Failure(ForecastSourceIdentity(source.provider, source.family))
        } else acquired
        diagnostics.sourceTiming(source.provider, source.family, result is ForecastSourceResult.Success,
            elapsed, (System.nanoTime() - acquisitionStarted) / 1_000_000L)
        return result
    }

    private fun execute(source: SourceAttempt, acquisitionStarted: Long = System.nanoTime()): ForecastSourceResult {
        val started = System.nanoTime()
        val result = attempt(source.provider, source.family, source.fetch)
        diagnostics.sourceTiming(
            source.provider, source.family, result is ForecastSourceResult.Success,
            (System.nanoTime() - started) / 1_000_000L,
            (System.nanoTime() - acquisitionStarted) / 1_000_000L,
        )
        return result
    }

    private fun planAttempts(
        location: ForecastLocation,
        generatedAt: Instant,
    ): List<SourceAttempt> {
        val coordinate = ForecastCoordinate(
            latitude = location.latitude,
            longitude = location.longitude,
        )
        val modelRun = ForecastOfficialRunPolicy.selectModelRun(generatedAt)
        val hourlyForecastHour = ForecastOfficialRunPolicy.hourlyForecastHour(modelRun, generatedAt)
        val ecmwfForecastHour = ForecastOfficialRunPolicy.ecmwfForecastHour(modelRun, generatedAt)

        return listOf(
            SourceAttempt(ForecastProvider.NOAA_NOMADS, ModelFamily.NOAA_GFS) {
                sourceExecutor.noaa(
                    modelRun = modelRun,
                    forecastHour = hourlyForecastHour,
                    coordinate = coordinate,
                    location = location,
                    generatedAt = generatedAt,
                )
            },
            SourceAttempt(ForecastProvider.OPEN_METEO, ModelFamily.NOAA_GFS) {
                sourceExecutor.openMeteo(
                    model = OpenMeteoModel.NOAA_GFS_GLOBAL,
                    coordinate = coordinate,
                    location = location,
                    generatedAt = generatedAt,
                )
            },
            SourceAttempt(ForecastProvider.ECMWF_OPEN_DATA, ModelFamily.ECMWF_IFS) {
                sourceExecutor.ecmwf(
                    modelRun = modelRun,
                    forecastHour = ecmwfForecastHour,
                    coordinate = coordinate,
                    location = location,
                    generatedAt = generatedAt,
                )
            },
            SourceAttempt(ForecastProvider.OPEN_METEO, ModelFamily.ECMWF_IFS) {
                sourceExecutor.openMeteo(
                    model = OpenMeteoModel.ECMWF_IFS,
                    coordinate = coordinate,
                    location = location,
                    generatedAt = generatedAt,
                )
            },
            SourceAttempt(ForecastProvider.DWD_OPEN_DATA, ModelFamily.DWD_ICON) {
                dwdWithPublicationFallback(
                    modelRun = modelRun,
                    forecastHour = hourlyForecastHour,
                    coordinate = coordinate,
                    location = location,
                    generatedAt = generatedAt,
                )
            },
            SourceAttempt(ForecastProvider.OPEN_METEO, ModelFamily.DWD_ICON) {
                sourceExecutor.openMeteo(
                    model = OpenMeteoModel.DWD_ICON_GLOBAL,
                    coordinate = coordinate,
                    location = location,
                    generatedAt = generatedAt,
                )
            },
        )
    }

    private fun isFullHorizon(forecast: SourceForecast): Boolean =
        forecast.hourly.size == FORECAST_HORIZON_HOURS &&
            forecast.hourly.zipWithNext().all { (previous, next) ->
                Duration.between(previous.time, next.time) == FORECAST_HOURLY_CADENCE
            }

    private fun combine(results: List<ForecastSourceResult>): M1ForecastEngineResult {
        val baseline = results
            .filterIsInstance<ForecastSourceResult.Success>()
            .firstOrNull { result -> result.forecast.origin.provider == ForecastProvider.OPEN_METEO }
            ?.forecast

        if (baseline == null) {
            results.forEach { result ->
                diagnostics.sourceResult(
                    result.identity.provider,
                    result.identity.modelFamily,
                    result is ForecastSourceResult.Success,
                )
            }
            return M1ForecastEngineResult.Unavailable(
                successfulCrossChecks = results
                    .filterIsInstance<ForecastSourceResult.Success>()
                    .map { it.identity }
                    .filter { it.provider != ForecastProvider.OPEN_METEO }
                    .map { it.toM1Identity() },
                failedSources = results
                    .filterIsInstance<ForecastSourceResult.Failure>()
                    .map { it.identity.toM1Identity() },
            )
        }

        val horizonTimes = baseline.hourly.map { it.time }
        require(horizonTimes.size == FORECAST_HORIZON_HOURS) {
            "M1 baseline must contain exactly $FORECAST_HORIZON_HOURS hourly points"
        }
        require(horizonTimes.zipWithNext().all { (previous, next) ->
            Duration.between(previous, next) == FORECAST_HOURLY_CADENCE
        }) {
            "M1 baseline must use an exact hourly cadence"
        }
        val horizon = horizonTimes.toHashSet()
        val horizonResults = results.map { result -> result.withinHorizon(horizon) }
        horizonResults.forEach { result ->
            val usable = result is ForecastSourceResult.Success
            diagnostics.sourceResult(result.identity.provider, result.identity.modelFamily, usable)
            diagnostics.sourceHorizonResult(result.identity.provider, result.identity.modelFamily, usable)
        }

        val combined = orchestrator.combine(horizonResults)
        require(combined is ForecastOrchestrationResult.Available) {
            "A validated M1 72-hour baseline must produce an available forecast"
        }
        require(combined.forecast.hourly.map { it.weather.time } == horizonTimes) {
            "M1 fused forecast must preserve the exact 72-hour baseline horizon"
        }
        val successfulForecasts = horizonResults
            .filterIsInstance<ForecastSourceResult.Success>()
            .map { it.forecast }
        return M1ForecastEngineResult.Available(
            forecast = combined.forecast,
            sourceForecasts = successfulForecasts,
            successfulSources = combined.successfulSources.map { it.toM1Identity() },
            failedSources = combined.failedSources.map { it.toM1Identity() },
        )
    }

    private fun dwdWithPublicationFallback(
        modelRun: Instant,
        forecastHour: Int,
        coordinate: ForecastCoordinate,
        location: ForecastLocation,
        generatedAt: Instant,
    ): SourceForecast {
        val validTime = modelRun.plusSeconds(forecastHour * 3600L)
        fun fetch(run: Instant): SourceForecast {
            val hour = ForecastOfficialRunPolicy.hourlyForecastHour(run, generatedAt)
            val forecast = sourceExecutor.dwd(run, hour, coordinate, location, generatedAt)
            require(forecast.origin.modelRun == run && forecast.hourly.singleOrNull()?.time == validTime) {
                "DWD cross-check must preserve the requested run and valid time"
            }
            return forecast
        }

        // Only a missing published run permits older DWD evidence; never retry invalid data.
        var candidate = modelRun
        repeat(DWD_PREVIOUS_CYCLE_LIMIT) {
            try {
                return fetch(candidate)
            } catch (failure: ForecastTransportFailure) {
                if (failure.failure.httpStatus != 404) throw failure
                candidate = candidate.minusSeconds(DWD_CYCLE_HOURS * 3600L)
            }
        }
        return fetch(candidate)
    }

    private fun attempt(
        provider: ForecastProvider,
        modelFamily: ModelFamily,
        block: () -> SourceForecast,
    ): ForecastSourceResult {
        val identity = ForecastSourceIdentity(provider, modelFamily)
        return try {
            val forecast = diagnosticStage(diagnostics, provider, modelFamily, ForecastDiagnosticStage.SOURCE_EXECUTION, block)
            diagnosticStage(diagnostics, provider, modelFamily, ForecastDiagnosticStage.SOURCE_IDENTITY) {
                require(forecast.origin.provider == provider && forecast.origin.modelFamily == modelFamily) {
                    "Forecast source provenance does not match the attempted source identity"
                }
            }
            ForecastSourceResult.Success(forecast)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            ForecastSourceResult.Failure(identity)
        } catch (_: LinkageError) {
            ForecastSourceResult.Failure(identity)
        }
    }

    private fun ForecastSourceResult.withinHorizon(
        horizon: Set<Instant>,
    ): ForecastSourceResult = when (this) {
        is ForecastSourceResult.Failure -> this
        is ForecastSourceResult.Success -> {
            val hourly = forecast.hourly.filter { it.time in horizon }
            if (hourly.isEmpty()) {
                diagnostics.sourceFailure(
                    identity.provider, identity.modelFamily,
                    ForecastDiagnosticFailure(ForecastDiagnosticStage.HORIZON_SELECTION, ForecastDiagnosticFailureReason.OUTSIDE_HORIZON),
                )
                ForecastSourceResult.Failure(identity)
            } else if (hourly.size == forecast.hourly.size) {
                this
            } else {
                ForecastSourceResult.Success(
                    SourceForecast(
                        origin = forecast.origin,
                        location = forecast.location,
                        hourly = hourly,
                    ),
                )
            }
        }
    }

    companion object {
        fun android(context: Context): M1ForecastEngine =
            android(
                context = context,
                transport = DefaultBoundedHttpsTransport(),
            )

        /**
         * Android production entry point for callers that have already assembled M4 verification
         * samples. Observation/history I/O stays outside synchronous forecast fusion.
         */
        fun android(
            context: Context,
            verificationSamples: VerificationWeightSampleSource,
            diagnostics: ForecastDiagnosticProbe = NoOpForecastDiagnosticProbe,
        ): M1ForecastEngine =
            android(
                context = context,
                transport = DefaultBoundedHttpsTransport(),
                verificationSamples = verificationSamples,
                diagnostics = diagnostics,
            )

        internal fun android(
            context: Context,
            transport: BoundedHttpsTransport,
        ): M1ForecastEngine = M1ForecastEngine(
            sourceExecutor = productionForecastSourceExecutor(
                context = context,
                transport = transport,
            ),
        )

        internal fun android(
            context: Context,
            transport: BoundedHttpsTransport,
            verificationSamples: VerificationWeightSampleSource,
            diagnostics: ForecastDiagnosticProbe = NoOpForecastDiagnosticProbe,
        ): M1ForecastEngine =
            verificationWeightedM1ForecastEngine(
                sourceExecutor = productionForecastSourceExecutor(
                    context = context,
                    transport = transport,
                    diagnostics = diagnostics,
                ),
                sampleSource = verificationSamples,
                diagnostics = diagnostics,
            )
    }
}

private fun ForecastSourceIdentity.toM1Identity(): M1ForecastSourceIdentity =
    M1ForecastSourceIdentity(
        provider = provider,
        modelFamily = modelFamily,
    )
