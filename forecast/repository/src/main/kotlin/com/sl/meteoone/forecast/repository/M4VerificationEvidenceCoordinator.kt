package com.sl.meteoone.forecast.repository

import com.sl.meteoone.core.database.DefaultVerificationSampleProducer
import com.sl.meteoone.core.database.ForecastVerificationHistoryStore
import com.sl.meteoone.core.database.StoredVerificationForecastRun
import com.sl.meteoone.core.database.StoredVerificationObservationSeries
import com.sl.meteoone.core.database.VerificationObservationStore
import com.sl.meteoone.core.database.VerificationSampleProducer
import android.database.sqlite.SQLiteException
import android.content.Context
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
import com.sl.meteoone.forecast.data.execution.OpenMeteoPublicationHints
import com.sl.meteoone.forecast.verification.VerificationWeightSampleSource
import com.sl.meteoone.verification.data.ghcnh.GHCNH_SOURCE_ID
import com.sl.meteoone.verification.data.ghcnh.GhcnhDiagnosticIssue
import com.sl.meteoone.verification.data.ghcnh.GhcnhVariable
import com.sl.meteoone.verification.data.ghcnh.GhcnhEndpoint
import com.sl.meteoone.verification.data.ghcnh.GhcnhDiagnosticStage
import com.sl.meteoone.verification.data.ghcnh.GhcnhDiagnosticReason
import com.sl.meteoone.verification.data.ghcnh.GhcnhObservationSource
import com.sl.meteoone.verification.data.ghcnh.GhcnhObservationsResult
import com.sl.meteoone.verification.data.ghcnh.GhcnhStationCandidateRanker
import com.sl.meteoone.verification.data.ghcnh.GhcnhStationCandidateSource
import com.sl.meteoone.verification.data.ghcnh.GhcnhStationCandidatesResult
import com.sl.meteoone.verification.domain.VerificationSample
import com.sl.meteoone.verification.domain.ObservationStation
import com.sl.meteoone.verification.data.wis2.WIS2_SURFACE_SOURCE_IDS
import com.sl.meteoone.verification.data.wis2.Wis2StationCatalog
import com.sl.meteoone.verification.data.wis2.Wis2SurfaceAcquirer
import com.sl.meteoone.verification.data.wis2.Wis2SurfaceSeries
import com.sl.meteoone.forecast.data.grib.androidSynopDecoder
import com.sl.meteoone.verification.data.wis2.Wis2SurfaceDecoder
import com.sl.meteoone.verification.data.wis2.Wis2DecodedSurface
import com.sl.meteoone.forecast.domain.ForecastObservationSource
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
private val rainDurations = GhcnhVariable.entries.mapNotNull { it.precipitationDuration }.toSet()
private val M4_WIS2_FRESH_AGE: Duration = Duration.ofHours(24)
private val M4_PUBLICATION_GUARD: Duration = Duration.ofHours(7)
private val M4_RETRY_COOLDOWN: Duration = Duration.ofHours(1)
private val M4_FORECAST_HORIZON: Duration = Duration.ofHours(72)
private val M4_RECENT_CYCLE_LOOKBACK: Duration = Duration.ofHours(72)
private val M4_CYCLE_INTERVAL: Duration = Duration.ofHours(6)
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

internal fun interface M4IndividualRunSource {
    fun acquire(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        timeZoneId: String,
        identities: List<ExactRunSourceIdentity>,
        capturedAt: Instant,
    ): ExactRunAcquisitionResult
}

internal fun interface M4PublicationHintSource {
    suspend fun latest(evaluatedAt: Instant): Map<ModelFamily, Instant>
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

internal fun interface M4FreshObservationSource {
    suspend fun acquire(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        startInclusive: Instant,
        endExclusive: Instant,
        alreadyStored: Map<ObservationStation, Set<Instant>>,
    ): Wis2SurfaceSeries?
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
    private val wis2Source: M4FreshObservationSource? = null,
    private val individualRunSource: M4IndividualRunSource? = null,
    private val publicationHintSource: M4PublicationHintSource? = null,
    private val diagnosticInserted: (Int) -> Unit = {},

) : M4VerificationEvidenceSource {
    private var attemptCoordinate: ForecastCoordinate? = null
    private val lastAttempts = mutableMapOf<Instant, Instant>()
    private val lastIndividualAttempts = mutableMapOf<ExactRunSourceIdentity, Instant>()
    private var lastPublicationHintAttempt: Instant? = null
    private var publicationHints = emptyMap<ModelFamily, Instant>()
    private var lastRainAttempt: Triple<ForecastCoordinate, Int?, Instant>? = null
    private var lastWis2Attempt: Triple<ForecastCoordinate, Int?, Instant>? = null

    suspend fun prepareStoredSamples(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        evaluatedAt: Instant,
    ): List<VerificationSample> {
        val from = evaluatedAt.minus(M4_SAMPLE_WINDOW)
        val observations = readBestStoredSeries(coordinate, elevationMeters, from, evaluatedAt)
            ?: return emptyList()
        return matchedSamples(historyStore.readSince(coordinate, from), observations, evaluatedAt)
    }

    private fun StoredVerificationForecastRun.officialRainIntervals(at: Instant) =
        hourly.asSequence().filter { it.precipitationMm != null }.mapNotNull { it.precipitationInterval }
            .filter { it.duration in rainDurations && firstCapturedAt <= it.start && it.end <= at }

    private fun officialRain(history: List<StoredVerificationForecastRun>, at: Instant) =
        history.asSequence().filter {
            it.provider == ForecastProvider.NOAA_NOMADS || it.provider == ForecastProvider.ECMWF_OPEN_DATA ||
                it.provider == ForecastProvider.DWD_OPEN_DATA
        }
            .flatMap { it.officialRainIntervals(at) }

    private suspend fun storedRain(
        coordinate: ForecastCoordinate,
        elevation: Int?,
        at: Instant,
    ): StoredVerificationObservationSeries? = readStoredSeries(
        setOf(GHCNH_SOURCE_ID), coordinate, elevation, at.minus(M4_SAMPLE_WINDOW), at,
        stopAfter = { it.precipitationObservations.isNotEmpty() },
    ).firstOrNull { it.precipitationObservations.isNotEmpty() }?.copy(surfaceObservations = emptyList())

    private suspend fun matchedSamples(
        history: List<StoredVerificationForecastRun>,
        surface: StoredVerificationObservationSeries,
        at: Instant,
    ): List<VerificationSample> =
        history.filter { it.isDailyWeightCapture() && !it.firstCapturedAt.isAfter(at) }.flatMap { run ->
            currentCoroutineContext().ensureActive()
            sampleProducer.produce(run, surface)
        }

    private suspend fun supplementRain(
        coordinate: ForecastCoordinate,
        elevation: Int?,
        at: Instant,
    ) {
        lastRainAttempt?.let { (target, height, previous) ->
            if (target == coordinate && height == elevation && at >= previous &&
                at < previous.plus(Duration.ofDays(1))
            ) return
        }
        val recent = storedRain(coordinate, elevation, at)?.precipitationObservations
            ?.any { it.interval.end >= at.minus(Duration.ofDays(1)) } == true
        if (recent) return
        lastRainAttempt = Triple(coordinate, elevation, at)
        try {
            refreshObservations(coordinate, elevation, at.minus(M4_SAMPLE_WINDOW), at, rainOnly = true)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            diagnostics.m4ObservationIssue(ForecastDiagnosticFailure(
                ForecastDiagnosticStage.GHCNH_SUPPLEMENT, ForecastDiagnosticFailureReason.UNEXPECTED,
            ))
        }
    }

    suspend fun catchUp(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        timeZoneId: String,
        evaluatedAt: Instant,
        onInserted: (Int) -> Unit = {},
        onCount: (Int) -> Unit = {},
    ) {
        acquireEvidence(coordinate, elevationMeters, timeZoneId, evaluatedAt, onInserted, onCount)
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
        onInserted: (Int) -> Unit = diagnosticInserted,
        onCount: (Int) -> Unit = {},
    ): AcquiredEvidence {
        currentCoroutineContext().ensureActive()
        val fromInclusive = evaluatedAt.minus(M4_SAMPLE_WINDOW)
        diagnostics.m4Stage(M4DiagnosticStage.HISTORY_READ)
        var history = historyStore.readSince(coordinate, fromInclusive)
        onCount(history.size)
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
            lastIndividualAttempts.clear()
            attemptCoordinate = coordinate
        }
        lastAttempts.entries.removeAll { (run, attemptedAt) ->
            run.isBefore(fromInclusive) || attemptedAt.isAfter(evaluatedAt)
        }
        lastIndividualAttempts.entries.removeAll { (identity, attemptedAt) ->
            identity.modelRun.isBefore(evaluatedAt.minus(M4_RECENT_CYCLE_LOOKBACK)) || attemptedAt.isAfter(evaluatedAt)
        }
        val individualRuns = individualRunSource?.let {
            val hints = refreshPublicationHints(evaluatedAt)
            diagnostics.m4PublicationHints(hints.size)
            planIndividualRuns(history, coordinate, elevationMeters, timeZoneId, evaluatedAt, lastIndividualAttempts, hints)
        }.orEmpty()
        if (individualRuns.isNotEmpty()) {
            diagnostics.m4RunAcquisition(true)
            diagnostics.m4Stage(M4DiagnosticStage.EXACT_RUN_ACQUISITION)
            individualRuns.forEach { lastIndividualAttempts[it] = evaluatedAt }
            currentCoroutineContext().ensureActive()
            val acquired = requireNotNull(individualRunSource).acquire(
                coordinate, elevationMeters, timeZoneId, individualRuns, evaluatedAt,
            )
            val returned = acquired.forecasts.map { forecast ->
                ExactRunSourceIdentity(
                    forecast.origin.provider, forecast.origin.modelFamily, requireNotNull(forecast.origin.modelRun),
                )
            } + acquired.failedSources
            check(returned.toSet() == individualRuns.toSet() && returned.size == individualRuns.size) {
                "Individual exact-run response identities must match the request"
            }
            currentCoroutineContext().ensureActive()
            diagnostics.m4Stage(M4DiagnosticStage.HISTORY_ARCHIVE)
            val inserted = if (acquired.forecasts.isNotEmpty()) {
                historyStore.archive(coordinate, acquired.forecasts).insertedRuns
            } else 0
            onInserted(inserted)
            diagnostics.m4IndividualRunResults(acquired.forecasts.size, acquired.failedSources.size, inserted)
            diagnostics.m4Stage(M4DiagnosticStage.HISTORY_REREAD)
            history = historyStore.readSince(coordinate, fromInclusive)
            onCount(history.size)
            diagnostics.m4StoredRuns(history.size)
        }
        val runsToAcquire = planRunsToAcquire(
            history, observations, evaluatedAt, lastAttempts,
            maxRuns = if (individualRuns.isEmpty()) M4_MAX_RUNS_PER_REFRESH else 1,
        )
        val attemptedRunAcquisition = runsToAcquire.isNotEmpty()
        diagnostics.m4RunAcquisition(attemptedRunAcquisition || individualRuns.isNotEmpty())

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
            val archived = historyStore.archive(
                coordinate = coordinate,
                forecasts = newForecasts,
            )
            onInserted(archived.insertedRuns)
            diagnostics.m4Stage(M4DiagnosticStage.HISTORY_REREAD)
            history = historyStore.readSince(coordinate, fromInclusive)
            onCount(history.size)
            diagnostics.m4StoredRuns(history.size)
        }

        // WIS2 has short retention: try fresh observations independently of exact-run acquisition
        // or the age of a GHCNh archive. This is never part of ordinary foreground preparation.
        refreshWis2(coordinate, elevationMeters, fromInclusive, evaluatedAt)?.let {
            observations = it
        }
        if (observations?.isFreshWis2(evaluatedAt) == true) {
            if (officialRain(history, evaluatedAt).any()) {
                supplementRain(coordinate, elevationMeters, evaluatedAt)
            }
            return AcquiredEvidence(history, observations)
        }

        val shouldRefreshObservations =
            observations == null || observations.surfaceObservations.isEmpty() ||
                (
                    (attemptedRunAcquisition || individualRuns.isNotEmpty()) &&
                        observations.latestEvidenceAt()
                            ?.isBefore(evaluatedAt.minus(M4_OBSERVATION_REFRESH_AGE)) != false
                )

        if (shouldRefreshObservations) {
            observations = refreshObservations(
                coordinate = coordinate,
                elevationMeters = elevationMeters,
                startInclusive = fromInclusive,
                endExclusive = evaluatedAt,
            )?.takeIf { it.surfaceObservations.isNotEmpty() || observations == null } ?: observations
        }

        return AcquiredEvidence(history, observations)
    }

    private suspend fun refreshPublicationHints(evaluatedAt: Instant): Map<ModelFamily, Instant> {
        val source = publicationHintSource ?: return emptyMap()
        lastPublicationHintAttempt?.let { at ->
            if (!evaluatedAt.isBefore(at) && evaluatedAt.isBefore(at.plus(M4_RETRY_COOLDOWN))) return publicationHints
        }
        lastPublicationHintAttempt = evaluatedAt
        publicationHints = try {
            source.latest(evaluatedAt).filter { (family, run) ->
                family in M4_MODEL_FAMILIES && run.nano == 0 && run.epochSecond % 21600L == 0L &&
                    !run.isAfter(evaluatedAt) && !run.isBefore(evaluatedAt.minus(Duration.ofHours(24)))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            emptyMap()
        } catch (_: LinkageError) {
            emptyMap()
        }
        return publicationHints
    }

    override suspend fun prepareSamples(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        timeZoneId: String,
        evaluatedAt: Instant,
    ): List<VerificationSample> {
        val (history, selectedObservations) = acquireEvidence(coordinate, elevationMeters, timeZoneId, evaluatedAt)
        if (selectedObservations == null) {
            diagnostics.m4ObservationSource(null)
            diagnostics.m4Evidence(observationCount = 0, samples = emptyMap())
            return emptyList()
        }
        val observationCount = if (diagnostics.collecting) {
            selectedObservations.surfaceObservations.size + selectedObservations.precipitationObservations.size
        } else 0
        if (diagnostics.collecting) {
            val intervals = officialRain(history, evaluatedAt).toHashSet()
            val rain = if (selectedObservations.precipitationObservations.isEmpty() && intervals.isNotEmpty()) {
                storedRain(coordinate, elevationMeters, evaluatedAt)?.precipitationObservations.orEmpty()
            } else selectedObservations.precipitationObservations
            diagnostics.m4PrecipitationObservations(rain.size, rain.map { it.interval }.distinct().count { it in intervals })
            diagnostics.m4ObservationSource(
                if (selectedObservations.station.sourceId in WIS2_SURFACE_SOURCE_IDS) ForecastObservationSource.WIS2
                else ForecastObservationSource.GHCNH,
            )
            diagnostics.m4Evidence(observationCount, emptyMap())
        }
        currentCoroutineContext().ensureActive()
        diagnostics.m4Stage(M4DiagnosticStage.SAMPLE_MATCHING)
        val samples = matchedSamples(history, selectedObservations, evaluatedAt)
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
        val wis2 = if (wis2Source == null) emptyList() else readStoredSeries(
            WIS2_SURFACE_SOURCE_IDS, coordinate, elevationMeters, fromInclusive, endInclusive,
            stopAfter = { it.isFreshWis2(endInclusive) },
        )
        wis2.firstOrNull { it.isFreshWis2(endInclusive) }?.let { return it }
        val ghcnh = readStoredSeries(
            setOf(GHCNH_SOURCE_ID), coordinate, elevationMeters, fromInclusive, endInclusive,
            stopAfter = { it.surfaceObservations.isNotEmpty() },
        )
        return ghcnh.firstOrNull { it.surfaceObservations.isNotEmpty() } ?: wis2.firstOrNull() ?: ghcnh.firstOrNull()
    }

    private suspend fun readStoredSeries(
        sourceIds: Set<String>,
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        fromInclusive: Instant,
        endInclusive: Instant,
        stopAfter: (StoredVerificationObservationSeries) -> Boolean = { false },
    ): List<StoredVerificationObservationSeries> {
        val stations = sourceIds.sorted().flatMap { sourceId ->
            observationStore.readStations(sourceId).filter { it.sourceId == sourceId }
        }
        val ranked = storedStationRanker.rankStoredStations(coordinate, elevationMeters, stations)
        val result = ArrayList<StoredVerificationObservationSeries>()
        for (station in ranked) {
            currentCoroutineContext().ensureActive()
            val series = observationStore.readSince(station.sourceId, station.stationId, fromInclusive)
                ?.boundedAt(endInclusive)?.takeIf { it.hasUsableEvidence() } ?: continue
            result += series
            if (stopAfter(series)) break
        }
        return result
    }

    private suspend fun refreshWis2(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        startInclusive: Instant,
        endExclusive: Instant,
    ): StoredVerificationObservationSeries? {
        val source = wis2Source ?: return null
        lastWis2Attempt?.let { (target, elevation, at) ->
            if (target == coordinate && elevation == elevationMeters &&
                !endExclusive.isBefore(at) && endExclusive.isBefore(at.plus(M4_RETRY_COOLDOWN))
            ) return null
        }
        lastWis2Attempt = Triple(coordinate, elevationMeters, endExclusive)
        return try {
            currentCoroutineContext().ensureActive()
            diagnostics.m4Stage(M4DiagnosticStage.OBSERVATION_ACQUISITION)
            val known = readStoredSeries(
                WIS2_SURFACE_SOURCE_IDS, coordinate, elevationMeters,
                maxOf(startInclusive, endExclusive.minus(M4_WIS2_FRESH_AGE)), endExclusive,
            ).associate { series -> series.station to series.surfaceObservations.map { it.observedAt }.toSet() }
            val result = source.acquire(coordinate, elevationMeters, startInclusive, endExclusive, known)
            currentCoroutineContext().ensureActive()
            if (result == null) {
                diagnostics.m4ObservationIssue(ForecastDiagnosticFailure(
                    ForecastDiagnosticStage.WIS2_ACQUISITION, ForecastDiagnosticFailureReason.NO_USABLE_OBSERVATIONS,
                ))
                null
            } else {
                require(result.station.sourceId in WIS2_SURFACE_SOURCE_IDS)
                if (result.observations.isNotEmpty()) {
                    diagnostics.m4Stage(M4DiagnosticStage.OBSERVATION_ARCHIVE)
                    observationStore.archive(result.station, result.observations, emptyList())
                }
                observationStore.readSince(result.station.sourceId, result.station.stationId, startInclusive)
                    ?.boundedAt(endExclusive)?.takeIf { it.hasUsableEvidence() }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: LinkageError) {
            diagnostics.m4ObservationIssue(ForecastDiagnosticFailure(
                ForecastDiagnosticStage.WIS2_ACQUISITION, ForecastDiagnosticFailureReason.NATIVE_LINKAGE,
            ))
            null
        } catch (_: Exception) {
            diagnostics.m4ObservationIssue(ForecastDiagnosticFailure(
                ForecastDiagnosticStage.WIS2_ACQUISITION, ForecastDiagnosticFailureReason.UNEXPECTED,
            ))
            null
        }
    }

    private suspend fun refreshObservations(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        startInclusive: Instant,
        endExclusive: Instant,
        rainOnly: Boolean = false,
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
                candidates = if (rainOnly) candidates.take(1) else candidates,
                startInclusive = startInclusive,
                endExclusive = endExclusive,
            )
        ) {
            is GhcnhObservationsResult.Available -> result.series
            GhcnhObservationsResult.Unavailable -> return null
        }

        currentCoroutineContext().ensureActive()
        if (rainOnly && series.precipitationObservations.isEmpty()) return null
        diagnostics.m4Stage(M4DiagnosticStage.OBSERVATION_ARCHIVE)
        observationStore.archive(
            station = series.station,
            surfaceObservations = if (rainOnly) emptyList() else series.surfaceObservations,
            precipitationObservations = series.precipitationObservations,
        )
        return StoredVerificationObservationSeries(
            station = series.station,
            surfaceObservations = if (rainOnly) emptyList() else series.surfaceObservations,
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
        onInserted: (Int) -> Unit = {},
        onCount: (Int) -> Unit = {},
    ): Boolean = tryExclusive {
        coordinator.catchUp(coordinate, elevationMeters, timeZoneId, evaluatedAt, onInserted, onCount)
        true
    } ?: false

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
        return runForecast(coordinate, elevationMeters, timeZoneId, generatedAt, onTiming, null)
    }

    override suspend fun forecastProgressively(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        timeZoneId: String,
        generatedAt: Instant,
        onTiming: (ForegroundRefreshStage, Long) -> Unit,
        onPartial: suspend (ForecastRefreshSourceResult.Available) -> Unit,
    ): ForecastRefreshSourceResult =
        runForecast(coordinate, elevationMeters, timeZoneId, generatedAt, onTiming, onPartial)

    private suspend fun runForecast(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        timeZoneId: String,
        generatedAt: Instant,
        onTiming: (ForegroundRefreshStage, Long) -> Unit,
        onPartial: (suspend (ForecastRefreshSourceResult.Available) -> Unit)?,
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
                    if (onPartial == null) {
                        delegate.prepareForecast(coordinate, elevationMeters, timeZoneId, generatedAt)
                    } else {
                        delegate.prepareProgressively(coordinate, elevationMeters, timeZoneId, generatedAt) { step ->
                            sampleSource.replace(evidence.await())
                            val partial = step()
                            if (partial is ForecastRefreshSourceResult.Available) onPartial(partial)
                        }
                    }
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
    context: Context,
    historyStore: ForecastVerificationHistoryStore,
    observationStore: VerificationObservationStore,
    diagnostics: ForecastDiagnosticProbe = NoOpForecastDiagnosticProbe,
    diagnosticInserted: (Int) -> Unit = {},
): M4VerificationEvidenceCoordinator {
    val exactRuns = ExactRunForecastAcquirer.default()
    val publicationHints = OpenMeteoPublicationHints.default()
    val onObservationIssue: (GhcnhDiagnosticIssue) -> Unit = { issue ->
        diagnostics.m4ObservationIssue(issue.toForecastDiagnostic())
    }
    val stationCandidates = GhcnhStationCandidateSource.default(onObservationIssue)
    val observations = GhcnhObservationSource.default(onObservationIssue)
    val wis2Catalog by lazy { Wis2StationCatalog.bundled() }
    val decodeSynop = androidSynopDecoder(context)
    val wis2 = Wis2SurfaceAcquirer.default(Wis2SurfaceDecoder { payload ->
        decodeSynop(payload)?.let { report ->
            Wis2DecodedSurface(
                report.wmoId, report.observedAt, report.latitude, report.longitude,
                report.elevationMeters, report.temperatureKelvin, report.seaLevelPressurePa,
                report.windSpeedMps, report.windDirectionDegrees,
            )
        }
    })
    return M4VerificationEvidenceCoordinator(
        historyStore = historyStore,
        observationStore = observationStore,
        diagnostics = diagnostics,
        diagnosticInserted = diagnosticInserted,
        wis2Source = M4FreshObservationSource { coordinate, elevation, start, end, stored ->
            val coroutine = currentCoroutineContext()
            wis2.acquire(wis2Catalog, coordinate, elevation, start, end, stored) { coroutine.ensureActive() }
        },
        publicationHintSource = M4PublicationHintSource { at -> publicationHints.latest(at) },
        individualRunSource = M4IndividualRunSource { coordinate, elevation, timeZoneId, identities, capturedAt ->
            exactRuns.acquireIndividual(coordinate, elevation, timeZoneId, identities, capturedAt)
        },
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

private fun StoredVerificationForecastRun.isDailyWeightCapture(): Boolean =
    provider == ForecastProvider.OPEN_METEO && modelRun.nano == 0 && modelRun.epochSecond % 86400L == 0L

// One candidate per family. A later observed source run is a scheduling hint,
// never proof that an earlier archive cycle is available.
private fun planIndividualRuns(
    history: List<StoredVerificationForecastRun>,
    coordinate: ForecastCoordinate,
    elevationMeters: Int?,
    timeZoneId: String,
    evaluatedAt: Instant,
    attempts: Map<ExactRunSourceIdentity, Instant>,
    publicationHints: Map<ModelFamily, Instant>,
): List<ExactRunSourceIdentity> {
    val cutoff = evaluatedAt.minus(M4_RECENT_CYCLE_LOOKBACK)
    val existing = history.filter { it.provider == ForecastProvider.OPEN_METEO }
        .mapTo(hashSetOf()) { ExactRunSourceIdentity(it.provider, it.modelFamily, it.modelRun) }
    return M4_MODEL_FAMILIES.mapNotNull { family ->
        val directProvider = when (family) {
            ModelFamily.ECMWF_IFS -> ForecastProvider.ECMWF_OPEN_DATA
            ModelFamily.DWD_ICON -> ForecastProvider.DWD_OPEN_DATA
            ModelFamily.NOAA_GFS -> ForecastProvider.NOAA_NOMADS
            else -> return@mapNotNull null
        }
        val observed = history.asSequence().filter {
            it.modelFamily == family && (it.provider == ForecastProvider.OPEN_METEO || it.provider == directProvider) &&
                it.coordinate == coordinate && it.elevationMeters == elevationMeters && it.timeZoneId == timeZoneId &&
                !it.firstCapturedAt.isAfter(evaluatedAt) && !it.modelRun.isAfter(evaluatedAt) &&
                it.modelRun.nano == 0 && it.modelRun.epochSecond % 21600L == 0L
        }.maxOfOrNull { it.modelRun }
        val hint = publicationHints[family]
        val latest = listOfNotNull(observed, hint).maxOrNull() ?: return@mapNotNull null
        generateSequence(latest) { it.minus(M4_CYCLE_INTERVAL) }
            .takeWhile { !it.isBefore(cutoff) }
            .filter { run -> run.epochSecond % 86400L != 0L ||
                (run == hint && evaluatedAt.isBefore(run.plus(M4_PUBLICATION_GUARD))) }
            .map { ExactRunSourceIdentity(ForecastProvider.OPEN_METEO, family, it) }
            .filter { it !in existing }
            .filter { identity ->
                attempts[identity]?.let { !evaluatedAt.isBefore(it.plus(M4_RETRY_COOLDOWN)) } != false
            }
            .sortedWith(compareBy<ExactRunSourceIdentity> { it in attempts }.thenByDescending { it.modelRun })
            .firstOrNull()
    }
}

private fun planRunsToAcquire(
    history: List<StoredVerificationForecastRun>,
    observations: StoredVerificationObservationSeries?,
    evaluatedAt: Instant,
    lastAttempts: Map<Instant, Instant>,
    maxRuns: Int = M4_MAX_RUNS_PER_REFRESH,
): List<Instant> {
    val completeRuns = history
        .filter { it.provider == ForecastProvider.OPEN_METEO }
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
        selected += due.filter { it in overlapping && it !in selected }.take(maxRuns - selected.size)
    }
    if (completeRecent.size < M4_TARGET_COMPLETE_RUNS && selected.size < maxRuns) {
        selected += due.filterNot { it in selected }.take(maxRuns - selected.size)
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

private fun StoredVerificationObservationSeries.isFreshWis2(at: Instant): Boolean =
    station.sourceId in WIS2_SURFACE_SOURCE_IDS &&
        latestEvidenceAt()?.let { !it.isBefore(at.minus(M4_WIS2_FRESH_AGE)) && !it.isAfter(at) } == true
