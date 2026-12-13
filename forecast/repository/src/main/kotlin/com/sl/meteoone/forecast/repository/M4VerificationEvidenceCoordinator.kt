package com.sl.meteoone.forecast.repository

import com.sl.meteoone.core.database.DefaultVerificationSampleProducer
import com.sl.meteoone.core.database.ForecastVerificationHistoryStore
import com.sl.meteoone.core.database.StoredVerificationForecastRun
import com.sl.meteoone.core.database.StoredVerificationObservationSeries
import com.sl.meteoone.core.database.VerificationObservationStore
import com.sl.meteoone.core.database.VerificationSampleProducer
import android.database.sqlite.SQLiteException
import com.sl.meteoone.core.model.ForecastCoordinate
import com.sl.meteoone.core.model.ForecastProvider
import com.sl.meteoone.core.model.SourceForecast
import com.sl.meteoone.core.model.ModelFamily
import com.sl.meteoone.forecast.domain.ForecastDiagnosticProbe
import com.sl.meteoone.forecast.domain.ForecastDiagnosticFailure
import com.sl.meteoone.forecast.domain.ForecastDiagnosticFailureReason
import com.sl.meteoone.forecast.domain.ForecastDiagnosticStage
import com.sl.meteoone.forecast.domain.ForecastObservationEndpoint
import com.sl.meteoone.forecast.domain.ForecastDiagnosticTiming
import com.sl.meteoone.forecast.domain.ForecastWeightParameter
import com.sl.meteoone.forecast.domain.M4DiagnosticStage
import com.sl.meteoone.forecast.domain.M4DiagnosticFailureKind
import com.sl.meteoone.forecast.domain.NoOpForecastDiagnosticProbe
import com.sl.meteoone.forecast.data.execution.ExactRunAcquisitionResult
import com.sl.meteoone.forecast.data.execution.ExactRunSourceIdentity
import com.sl.meteoone.forecast.data.execution.ExactRunForecastAcquirer
import com.sl.meteoone.forecast.verification.VerificationWeightSampleSource
import com.sl.meteoone.verification.data.ghcnh.GHCNH_SOURCE_ID
import com.sl.meteoone.verification.data.ghcnh.GhcnhDiagnosticIssue
import com.sl.meteoone.verification.data.ghcnh.GhcnhEndpoint
import com.sl.meteoone.verification.data.ghcnh.GhcnhDiagnosticStage
import com.sl.meteoone.verification.data.ghcnh.GhcnhDiagnosticReason
import com.sl.meteoone.verification.data.ghcnh.GhcnhObservationSource
import com.sl.meteoone.verification.data.ghcnh.GhcnhObservationsResult
import com.sl.meteoone.verification.data.ghcnh.GhcnhStationCandidateRanker
import com.sl.meteoone.verification.data.ghcnh.GhcnhStationCandidateSource
import com.sl.meteoone.verification.data.ghcnh.GhcnhStationCandidatesResult
import com.sl.meteoone.verification.domain.VerificationSample
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val M4_TARGET_COMPLETE_RUNS = 14
private const val M4_MAX_RUNS_PER_REFRESH = 2
private const val M4_RUN_LOOKBACK_DAYS = 30L
private val M4_SAMPLE_WINDOW: Duration = Duration.ofDays(M4_RUN_LOOKBACK_DAYS)
private val M4_OBSERVATION_REFRESH_AGE: Duration = Duration.ofDays(7)
private val M4_PUBLICATION_GUARD: Duration = Duration.ofHours(7)
private val M4_RETRY_COOLDOWN: Duration = Duration.ofHours(1)
private val M4_FORECAST_HORIZON: Duration = Duration.ofHours(72)
private val M4_MODEL_FAMILIES = setOf(
    ModelFamily.ECMWF_IFS,
    ModelFamily.DWD_ICON,
    ModelFamily.NOAA_GFS,
)

internal fun interface M4ExactRunSource {
    fun acquire(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        timeZoneId: String,
        modelRuns: List<Instant>,
        capturedAt: Instant,
        alreadyCaptured: Set<ExactRunSourceIdentity>,
    ): ExactRunAcquisitionResult
}

internal fun interface M4StationCandidateSource {
    fun candidates(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        startInclusive: Instant,
        endExclusive: Instant,
    ): GhcnhStationCandidatesResult
}

internal fun interface M4ObservationSource {
    fun observations(
        candidates: List<com.sl.meteoone.verification.data.ghcnh.GhcnhStationCandidate>,
        startInclusive: Instant,
        endExclusive: Instant,
    ): GhcnhObservationsResult
}

internal fun interface M4VerificationEvidenceSource {
    suspend fun prepareSamples(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        timeZoneId: String,
        evaluatedAt: Instant,
    ): List<VerificationSample>
}

internal class M4VerificationEvidenceCoordinator(
    private val historyStore: ForecastVerificationHistoryStore,
    private val observationStore: VerificationObservationStore,
    private val exactRunSource: M4ExactRunSource,
    private val stationCandidateSource: M4StationCandidateSource,
    private val observationSource: M4ObservationSource,
    private val sampleProducer: VerificationSampleProducer = DefaultVerificationSampleProducer(),
    private val storedStationRanker: GhcnhStationCandidateRanker = GhcnhStationCandidateRanker(),
    private val diagnostics: ForecastDiagnosticProbe = NoOpForecastDiagnosticProbe,
) : M4VerificationEvidenceSource {
    private var attemptCoordinate: ForecastCoordinate? = null
    private val lastAttempts = mutableMapOf<Instant, Instant>()

    suspend fun prepareStoredSamples(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        evaluatedAt: Instant,
    ): List<VerificationSample> {
        val from = evaluatedAt.minus(M4_SAMPLE_WINDOW)
        val observations = readBestStoredSeries(coordinate, elevationMeters, from, evaluatedAt)
            ?: return emptyList()
        return historyStore.readSince(coordinate, from)
            .filter { !it.firstCapturedAt.isAfter(evaluatedAt) }
            .flatMap {
                currentCoroutineContext().ensureActive()
                sampleProducer.produce(it, observations)
            }
    }

    suspend fun catchUp(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        timeZoneId: String,
        evaluatedAt: Instant,
    ) {
        acquireEvidence(coordinate, elevationMeters, timeZoneId, evaluatedAt)
    }

    private data class AcquiredEvidence(
        val history: List<StoredVerificationForecastRun>,
        val observations: StoredVerificationObservationSeries?,
    )

    private suspend fun acquireEvidence(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        timeZoneId: String,
        evaluatedAt: Instant,
    ): AcquiredEvidence {
        currentCoroutineContext().ensureActive()
        val fromInclusive = evaluatedAt.minus(M4_SAMPLE_WINDOW)
        diagnostics.m4Stage(M4DiagnosticStage.HISTORY_READ)
        var history = historyStore.readSince(coordinate, fromInclusive)
        diagnostics.m4StoredRuns(history.size)
        diagnostics.m4Stage(M4DiagnosticStage.OBSERVATION_READ)
        var observations = readBestStoredSeries(
            coordinate = coordinate,
            elevationMeters = elevationMeters,
            fromInclusive = fromInclusive,
            endInclusive = evaluatedAt,
        )
        diagnostics.m4Stage(M4DiagnosticStage.RUN_PLANNING)
        if (attemptCoordinate != coordinate) {
            lastAttempts.clear()
            attemptCoordinate = coordinate
        }
        lastAttempts.entries.removeAll { (run, attemptedAt) ->
            run.isBefore(fromInclusive) || attemptedAt.isAfter(evaluatedAt)
        }
        val runsToAcquire = planRunsToAcquire(history, observations, evaluatedAt, lastAttempts)
        val attemptedRunAcquisition = runsToAcquire.isNotEmpty()
        diagnostics.m4RunAcquisition(attemptedRunAcquisition)

        if (attemptedRunAcquisition) {
            diagnostics.m4Stage(M4DiagnosticStage.EXACT_RUN_ACQUISITION)
            runsToAcquire.forEach { lastAttempts[it] = evaluatedAt }
            val alreadyCaptured = history.mapNotNull { stored ->
                if (stored.modelRun in runsToAcquire && stored.isCompleteExactCapture(
                        coordinate, elevationMeters, timeZoneId, evaluatedAt,
                    )
                ) {
                    ExactRunSourceIdentity(stored.provider, stored.modelFamily, stored.modelRun)
                } else null
            }.toSet()
            currentCoroutineContext().ensureActive()
            val acquired = exactRunSource.acquire(
                coordinate = coordinate,
                elevationMeters = elevationMeters,
                timeZoneId = timeZoneId,
                modelRuns = runsToAcquire,
                capturedAt = evaluatedAt,
                alreadyCaptured = alreadyCaptured,
            )
            currentCoroutineContext().ensureActive()
            diagnostics.m4Stage(M4DiagnosticStage.HISTORY_ARCHIVE)
            val newForecasts = acquired.forecasts.filterNot { forecast ->
                history.any { stored -> stored.covers(forecast) }
            }
            diagnostics.m4RunResults(
                acquired = acquired.forecasts.size,
                failed = acquired.failedSources.size,
                retained = acquired.forecasts.size - newForecasts.size,
                skipped = alreadyCaptured.size,
            )
            historyStore.archive(
                coordinate = coordinate,
                forecasts = newForecasts,
            )
            diagnostics.m4Stage(M4DiagnosticStage.HISTORY_REREAD)
            history = historyStore.readSince(coordinate, fromInclusive)
            diagnostics.m4StoredRuns(history.size)
        }

        val shouldRefreshObservations =
            observations == null ||
                (
                    attemptedRunAcquisition &&
                        observations.latestEvidenceAt()
                            ?.isBefore(evaluatedAt.minus(M4_OBSERVATION_REFRESH_AGE)) != false
                )

        if (shouldRefreshObservations) {
            observations = refreshObservations(
                coordinate = coordinate,
                elevationMeters = elevationMeters,
                startInclusive = fromInclusive,
                endExclusive = evaluatedAt,
            ) ?: observations
        }

        return AcquiredEvidence(history, observations)
    }

    override suspend fun prepareSamples(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        timeZoneId: String,
        evaluatedAt: Instant,
    ): List<VerificationSample> {
        val (history, selectedObservations) = acquireEvidence(coordinate, elevationMeters, timeZoneId, evaluatedAt)
        if (selectedObservations == null) {
            diagnostics.m4Evidence(observationCount = 0, samples = emptyMap())
            return emptyList()
        }
        val observationCount = if (diagnostics.collecting) {
            selectedObservations.surfaceObservations.size + selectedObservations.precipitationObservations.size
        } else 0
        if (diagnostics.collecting) {
            diagnostics.m4Evidence(observationCount, emptyMap())
        }
        currentCoroutineContext().ensureActive()
        diagnostics.m4Stage(M4DiagnosticStage.SAMPLE_MATCHING)
        val samples = history.flatMap { run ->
            currentCoroutineContext().ensureActive()
            sampleProducer.produce(
                forecast = run,
                observations = selectedObservations,
            )
        }
        if (diagnostics.collecting) {
            diagnostics.m4Evidence(
                observationCount = observationCount,
                samples = samples.groupingBy { sample ->
                    when (sample.parameter) {
                        com.sl.meteoone.verification.domain.VerificationParameter.TEMPERATURE ->
                            ForecastWeightParameter.TEMPERATURE
                        com.sl.meteoone.verification.domain.VerificationParameter.PRESSURE ->
                            ForecastWeightParameter.PRESSURE
                        com.sl.meteoone.verification.domain.VerificationParameter.WIND ->
                            ForecastWeightParameter.WIND
                        com.sl.meteoone.verification.domain.VerificationParameter.PRECIPITATION ->
                            ForecastWeightParameter.PRECIPITATION
                    }
                }.eachCount(),
            )
        }
        return samples
    }

    private suspend fun readBestStoredSeries(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        fromInclusive: Instant,
        endInclusive: Instant,
    ): StoredVerificationObservationSeries? {
        val stations = observationStore.readStations(GHCNH_SOURCE_ID)
            .filter { it.sourceId == GHCNH_SOURCE_ID }
        val ranked = storedStationRanker.rankStoredStations(
            target = coordinate,
            targetElevationMeters = elevationMeters,
            stations = stations,
        )
        ranked.forEach { station ->
            val series = observationStore.readSince(
                sourceId = station.sourceId,
                stationId = station.stationId,
                fromInclusive = fromInclusive,
            )?.boundedAt(endInclusive)
            if (series != null && series.hasUsableEvidence()) return series
        }
        return null
    }

    private suspend fun refreshObservations(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        startInclusive: Instant,
        endExclusive: Instant,
    ): StoredVerificationObservationSeries? {
        if (!startInclusive.isBefore(endExclusive)) return null
        currentCoroutineContext().ensureActive()
        diagnostics.m4Stage(M4DiagnosticStage.STATION_ACQUISITION)
        val candidates = when (
            val result = stationCandidateSource.candidates(coordinate, elevationMeters, startInclusive, endExclusive)
        ) {
            is GhcnhStationCandidatesResult.Available -> result.candidates
            GhcnhStationCandidatesResult.Unavailable -> return null
        }
        currentCoroutineContext().ensureActive()
        diagnostics.m4Stage(M4DiagnosticStage.OBSERVATION_ACQUISITION)
        val series = when (
            val result = observationSource.observations(
                candidates = candidates,
                startInclusive = startInclusive,
                endExclusive = endExclusive,
            )
        ) {
            is GhcnhObservationsResult.Available -> result.series
            GhcnhObservationsResult.Unavailable -> return null
        }

        currentCoroutineContext().ensureActive()
        diagnostics.m4Stage(M4DiagnosticStage.OBSERVATION_ARCHIVE)
        observationStore.archive(
            station = series.station,
            surfaceObservations = series.surfaceObservations,
            precipitationObservations = series.precipitationObservations,
        )
        return StoredVerificationObservationSeries(
            station = series.station,
            surfaceObservations = series.surfaceObservations,
            precipitationObservations = series.precipitationObservations,
        )
    }
}

internal class M4VerificationMaintenance(
    private val coordinator: M4VerificationEvidenceCoordinator,
) {
    private val mutex = Mutex()

    suspend fun <T : Any> tryExclusive(block: suspend () -> T): T? {
        if (!mutex.tryLock()) return null
        return try {
            block()
        } finally {
            mutex.unlock()
        }
    }

    suspend fun catchUp(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        timeZoneId: String,
        evaluatedAt: Instant,
    ) {
        tryExclusive {
            coordinator.catchUp(coordinate, elevationMeters, timeZoneId, evaluatedAt)
        }
    }

    suspend fun <T> exclusive(block: suspend () -> T): T = mutex.withLock { block() }
}

internal class RefreshScopedVerificationWeightSampleSource : VerificationWeightSampleSource {
    @Volatile
    private var current: List<VerificationSample> = emptyList()

    fun replace(samples: Collection<VerificationSample>) {
        current = samples.toList()
    }

    override fun samples(
        request: com.sl.meteoone.verification.domain.VerificationWeightRequest,
    ): Collection<VerificationSample> = current
}

internal class M4ForecastRefreshSource(
    private val coordinator: M4VerificationEvidenceSource,
    private val sampleSource: RefreshScopedVerificationWeightSampleSource,
    private val delegate: ForecastRefreshSource,
    private val diagnostics: ForecastDiagnosticProbe = NoOpForecastDiagnosticProbe,
) : ForecastRefreshSource {
    override suspend fun forecast(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        timeZoneId: String,
        generatedAt: Instant,
    ): ForecastRefreshSourceResult =
        forecastMeasured(coordinate, elevationMeters, timeZoneId, generatedAt) { _, _ -> }

    override suspend fun forecastMeasured(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        timeZoneId: String,
        generatedAt: Instant,
        onTiming: (ForegroundRefreshStage, Long) -> Unit,
    ): ForecastRefreshSourceResult {
        sampleSource.replace(emptyList())
        try {
            return coroutineScope {
                val evidence = async {
                    timed(ForecastDiagnosticTiming.M4_PREPARATION, ForegroundRefreshStage.LOCAL_EVIDENCE, onTiming) {
                        try {
                            coordinator.prepareSamples(
                                coordinate = coordinate,
                                elevationMeters = elevationMeters,
                                timeZoneId = timeZoneId,
                                evaluatedAt = generatedAt,
                            )
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            diagnostics.m4Failure(error.toM4FailureKind())
                            emptyList()
                        } catch (_: LinkageError) {
                            diagnostics.m4Failure(M4DiagnosticFailureKind.LINKAGE)
                            emptyList()
                        }
                    }
                }
                val combine = timed(ForecastDiagnosticTiming.FORECAST_ACQUISITION, ForegroundRefreshStage.FORECAST_ACQUISITION, onTiming) {
                    delegate.prepareForecast(coordinate, elevationMeters, timeZoneId, generatedAt)
                }
                sampleSource.replace(evidence.await())
                timed(ForecastDiagnosticTiming.FUSION, ForegroundRefreshStage.FUSION, onTiming) { combine() }
            }
        } finally {
            sampleSource.replace(emptyList())
        }
    }

    private suspend fun <T> timed(
        stage: ForecastDiagnosticTiming,
        foregroundStage: ForegroundRefreshStage,
        onTiming: (ForegroundRefreshStage, Long) -> Unit,
        block: suspend () -> T,
    ): T {
        val started = System.nanoTime()
        return try {
            block()
        } finally {
            val elapsed = (System.nanoTime() - started) / 1_000_000L
            diagnostics.refreshTiming(stage, elapsed)
            onTiming(foregroundStage, elapsed)
        }
    }
}

internal fun productionM4VerificationEvidenceCoordinator(
    historyStore: ForecastVerificationHistoryStore,
    observationStore: VerificationObservationStore,
    diagnostics: ForecastDiagnosticProbe = NoOpForecastDiagnosticProbe,
): M4VerificationEvidenceCoordinator {
    val exactRuns = ExactRunForecastAcquirer.default()
    val onObservationIssue: (GhcnhDiagnosticIssue) -> Unit = { issue ->
        diagnostics.m4ObservationIssue(issue.toForecastDiagnostic())
    }
    val stationCandidates = GhcnhStationCandidateSource.default(onObservationIssue)
    val observations = GhcnhObservationSource.default(onObservationIssue)
    return M4VerificationEvidenceCoordinator(
        historyStore = historyStore,
        observationStore = observationStore,
        diagnostics = diagnostics,
        exactRunSource = M4ExactRunSource { coordinate, elevation, timeZoneId, runs, capturedAt, alreadyCaptured ->
            exactRuns.acquire(
                coordinate = coordinate,
                elevationMeters = elevation,
                timeZoneId = timeZoneId,
                modelRuns = runs,
                capturedAt = capturedAt,
                alreadyCaptured = alreadyCaptured,
            )
        },
        stationCandidateSource = M4StationCandidateSource { coordinate, elevation, start, end ->
            stationCandidates.candidates(
                target = coordinate,
                targetElevationMeters = elevation,
                availabilityYears = start.atOffset(ZoneOffset.UTC).year..end.minusNanos(1).atOffset(ZoneOffset.UTC).year,
            )
        },
        observationSource = M4ObservationSource { candidates, start, end ->
            observations.observations(
                candidates = candidates,
                startInclusive = start,
                endExclusive = end,
            )
        },
    )
}

private fun GhcnhDiagnosticIssue.toForecastDiagnostic(): ForecastDiagnosticFailure = ForecastDiagnosticFailure(
    stage = when (stage) {
        GhcnhDiagnosticStage.CATALOG_DOWNLOAD -> ForecastDiagnosticStage.GHCNH_CATALOG_DOWNLOAD
        GhcnhDiagnosticStage.CATALOG_PARSE -> ForecastDiagnosticStage.GHCNH_CATALOG_PARSE
        GhcnhDiagnosticStage.AVAILABILITY_DOWNLOAD -> ForecastDiagnosticStage.GHCNH_AVAILABILITY_DOWNLOAD
        GhcnhDiagnosticStage.AVAILABILITY_PARSE -> ForecastDiagnosticStage.GHCNH_AVAILABILITY_PARSE
        GhcnhDiagnosticStage.STATION_SELECTION -> ForecastDiagnosticStage.GHCNH_STATION_SELECTION
        GhcnhDiagnosticStage.YEAR_DOWNLOAD -> ForecastDiagnosticStage.GHCNH_YEAR_DOWNLOAD
        GhcnhDiagnosticStage.YEAR_PARSE -> ForecastDiagnosticStage.GHCNH_YEAR_PARSE
        GhcnhDiagnosticStage.NORMALIZATION -> ForecastDiagnosticStage.GHCNH_NORMALIZATION
    },
    reason = when (reason) {
        GhcnhDiagnosticReason.IO -> ForecastDiagnosticFailureReason.IO
        GhcnhDiagnosticReason.IO_DNS -> ForecastDiagnosticFailureReason.IO_DNS
        GhcnhDiagnosticReason.IO_CONNECTION -> ForecastDiagnosticFailureReason.IO_CONNECTION
        GhcnhDiagnosticReason.IO_TIMEOUT_OR_INTERRUPTED -> ForecastDiagnosticFailureReason.IO_TIMEOUT_OR_INTERRUPTED
        GhcnhDiagnosticReason.IO_TLS -> ForecastDiagnosticFailureReason.IO_TLS
        GhcnhDiagnosticReason.IO_PROTOCOL -> ForecastDiagnosticFailureReason.IO_PROTOCOL
        GhcnhDiagnosticReason.RESPONSE_TOO_LARGE -> ForecastDiagnosticFailureReason.RESPONSE_TOO_LARGE
        GhcnhDiagnosticReason.INVALID_RESPONSE -> ForecastDiagnosticFailureReason.INVALID_RESPONSE
        GhcnhDiagnosticReason.CANCELLED -> ForecastDiagnosticFailureReason.CANCELLED
        GhcnhDiagnosticReason.HTTP_STATUS -> ForecastDiagnosticFailureReason.HTTP_STATUS
        GhcnhDiagnosticReason.INVALID_DATA -> ForecastDiagnosticFailureReason.INVALID_DATA
        GhcnhDiagnosticReason.NO_ELIGIBLE_STATIONS -> ForecastDiagnosticFailureReason.NO_ELIGIBLE_STATIONS
        GhcnhDiagnosticReason.NO_USABLE_OBSERVATIONS -> ForecastDiagnosticFailureReason.NO_USABLE_OBSERVATIONS
        GhcnhDiagnosticReason.RECENTLY_MISSING -> ForecastDiagnosticFailureReason.RECENTLY_MISSING
    },
    httpStatus = httpStatus,
    observationEndpoint = when (endpoint) {
        GhcnhEndpoint.NCEI -> ForecastObservationEndpoint.NCEI
        GhcnhEndpoint.NODD -> ForecastObservationEndpoint.NODD
        null -> null
    },
)

private fun Exception.toM4FailureKind(): M4DiagnosticFailureKind = when (this) {
    is SQLiteException -> M4DiagnosticFailureKind.DATABASE
    is IllegalArgumentException -> M4DiagnosticFailureKind.INVALID_ARGUMENT
    is IllegalStateException -> M4DiagnosticFailureKind.INVALID_STATE
    is IOException -> M4DiagnosticFailureKind.IO
    is SecurityException -> M4DiagnosticFailureKind.SECURITY
    else -> M4DiagnosticFailureKind.UNEXPECTED
}

private fun StoredVerificationForecastRun.isCompleteExactCapture(
    target: ForecastCoordinate,
    targetElevation: Int?,
    targetTimeZone: String,
    evaluatedAt: Instant,
): Boolean {
    if (provider != ForecastProvider.OPEN_METEO || modelFamily !in M4_MODEL_FAMILIES ||
        coordinate != target || elevationMeters != targetElevation || timeZoneId != targetTimeZone ||
        firstCapturedAt.isBefore(modelRun) || firstCapturedAt.isAfter(evaluatedAt) ||
        hourly.size != 72
    ) return false
    val first = Duration.between(modelRun, hourly.first().validTime)
    if (first != Duration.ZERO && first != Duration.ofHours(1)) return false
    return hourly.withIndex().all { (index, point) ->
        val lead = first.plusHours(index.toLong())
        point.leadTime == lead && point.validTime == modelRun.plus(lead)
    }
}

private fun StoredVerificationForecastRun.covers(forecast: SourceForecast): Boolean {
    if (provider != forecast.origin.provider || modelFamily != forecast.origin.modelFamily ||
        modelRun != forecast.origin.modelRun
    ) return false
    val validTimes = hourly.mapTo(hashSetOf()) { it.validTime }
    return forecast.hourly.all { it.time in validTimes }
}

private fun planRunsToAcquire(
    history: List<StoredVerificationForecastRun>,
    observations: StoredVerificationObservationSeries?,
    evaluatedAt: Instant,
    lastAttempts: Map<Instant, Instant>,
): List<Instant> {
    val completeRuns = history
        .groupBy(StoredVerificationForecastRun::modelRun)
        .filterValues { runs ->
            runs.map(StoredVerificationForecastRun::modelFamily).toSet()
                .containsAll(M4_MODEL_FAMILIES)
        }
        .keys

    val latestEligibleDate = evaluatedAt
        .minus(M4_PUBLICATION_GUARD)
        .atOffset(ZoneOffset.UTC)
        .toLocalDate()
    val recentRuns = (0L until M4_RUN_LOOKBACK_DAYS).map { dayOffset ->
        latestEligibleDate
            .minusDays(dayOffset)
            .atStartOfDay()
            .toInstant(ZoneOffset.UTC)
    }.filterNot { it.isBefore(evaluatedAt.minus(M4_SAMPLE_WINDOW)) }

    val completeRecent = completeRuns.intersect(recentRuns.toSet())
    val due = recentRuns.filter { run ->
        run !in completeRecent && lastAttempts[run]?.let { attemptedAt ->
            !evaluatedAt.isBefore(attemptedAt.plus(M4_RETRY_COOLDOWN))
        } != false
    }.sortedWith(compareBy<Instant> { lastAttempts[it] != null }.thenBy { lastAttempts[it] })
    val observationTimes = observations?.let { series ->
        series.surfaceObservations.map { it.observedAt } +
            series.precipitationObservations.map { it.interval.end }
    }.orEmpty()
    val overlapping = recentRuns.filter { run ->
        val end = run.plus(M4_FORECAST_HORIZON)
        observationTimes.any { !it.isBefore(run) && !it.isAfter(end) }
    }
    val selected = linkedSetOf<Instant>()
    val latest = recentRuns.first()
    if (latest in due) selected += latest

    if (completeRecent.intersect(overlapping.toSet()).size < minOf(M4_TARGET_COMPLETE_RUNS, overlapping.size)) {
        selected += due.filter { it in overlapping && it !in selected }.take(M4_MAX_RUNS_PER_REFRESH - selected.size)
    }
    if (completeRecent.size < M4_TARGET_COMPLETE_RUNS && selected.size < M4_MAX_RUNS_PER_REFRESH) {
        selected += due.filterNot { it in selected }.take(M4_MAX_RUNS_PER_REFRESH - selected.size)
    }
    return selected.sorted()
}

private fun StoredVerificationObservationSeries.boundedAt(
    endInclusive: Instant,
): StoredVerificationObservationSeries = copy(
    surfaceObservations = surfaceObservations.filter {
        !it.observedAt.isAfter(endInclusive)
    },
    precipitationObservations = precipitationObservations.filter {
        !it.interval.end.isAfter(endInclusive)
    },
)

private fun StoredVerificationObservationSeries.hasUsableEvidence(): Boolean =
    surfaceObservations.isNotEmpty() || precipitationObservations.isNotEmpty()

private fun StoredVerificationObservationSeries.latestEvidenceAt(): Instant? =
    buildList {
        surfaceObservations.maxOfOrNull { it.observedAt }?.let(::add)
        precipitationObservations.maxOfOrNull { it.interval.end }?.let(::add)
    }.maxOrNull()
