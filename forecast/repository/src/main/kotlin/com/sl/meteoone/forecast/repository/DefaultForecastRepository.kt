package com.sl.meteoone.forecast.repository

import android.content.Context
import com.sl.meteoone.core.database.ForecastSnapshotDatabase
import com.sl.meteoone.core.database.ForecastSnapshotStore
import com.sl.meteoone.core.database.StoredForecastSourceIdentity
import com.sl.meteoone.core.model.ForecastCoordinate
import com.sl.meteoone.core.model.FusedForecast
import com.sl.meteoone.core.model.SourceForecast
import com.sl.meteoone.forecast.data.execution.M1ForecastEngine
import com.sl.meteoone.forecast.data.execution.M1ForecastEngineResult
import com.sl.meteoone.forecast.domain.ForecastDiagnosticTiming
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private val DEFAULT_FRESH_DURATION: Duration = Duration.ofHours(3)

internal fun createAndroidForecastRepository(context: Context): ForecastRepository {
    val appContext = context.applicationContext
    val sampleSource = RefreshScopedVerificationWeightSampleSource()
    val diagnostics = RefreshDiagnosticRecorder()
    val weightedEngine = M1ForecastEngine.android(
        context = appContext,
        verificationSamples = sampleSource,
        diagnostics = diagnostics,
    )
    val historyStore = ForecastSnapshotDatabase.openVerificationHistory(appContext)
    val journal = HistoryInsertionJournal(appContext.getSharedPreferences("history_insertions", Context.MODE_PRIVATE))
    val coordinator = productionM4VerificationEvidenceCoordinator(
        context = appContext,
        historyStore = historyStore,
        observationStore = ForecastSnapshotDatabase.openVerificationObservations(appContext),
        diagnostics = diagnostics,
        diagnosticInserted = { journal.record(HistoryInsertionPath.DIAGNOSTIC, it) },
    )
    val maintenance = M4VerificationMaintenance(coordinator)
    val delegate = M1ForecastRefreshSource(weightedEngine)
    return DefaultForecastRepository(
        store = ForecastSnapshotDatabase.open(appContext),
        refreshSource = M4ForecastRefreshSource(
            coordinator = coordinator,
            sampleSource = sampleSource,
            delegate = delegate,
            diagnostics = diagnostics,
        ),
        diagnosticRecorder = diagnostics,
        deliveredRunArchive = M4DeliveredRunArchive(historyStore),
        insertionJournal = journal,
        foregroundSource = M4ForecastRefreshSource(
            coordinator = M4VerificationEvidenceSource { coordinate, elevation, _, at ->
                coordinator.prepareStoredSamples(coordinate, elevation, at)
            },
            sampleSource = sampleSource,
            delegate = delegate,
        ),
        maintenance = maintenance,
        busyForegroundSource = M4ForecastRefreshSource(
            coordinator = M4VerificationEvidenceSource { _, _, _, _ -> emptyList() },
            sampleSource = sampleSource,
            delegate = delegate,
        ),
    )
}

internal sealed interface ForecastRefreshSourceResult {
    data class Available(
        val forecast: FusedForecast,
        val sourceForecasts: List<SourceForecast>,
        val failedSources: List<ForecastSourceIdentity>,
        val degraded: Boolean,
    ) : ForecastRefreshSourceResult

    data object Unavailable : ForecastRefreshSourceResult
}

internal fun interface ForecastRefreshSource {
    suspend fun forecast(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        timeZoneId: String,
        generatedAt: Instant,
    ): ForecastRefreshSourceResult

    suspend fun forecastMeasured(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        timeZoneId: String,
        generatedAt: Instant,
        onTiming: (ForegroundRefreshStage, Long) -> Unit,
    ): ForecastRefreshSourceResult = forecast(coordinate, elevationMeters, timeZoneId, generatedAt)

    suspend fun prepareForecast(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        timeZoneId: String,
        generatedAt: Instant,
    ): (suspend () -> ForecastRefreshSourceResult) = {
        forecast(coordinate, elevationMeters, timeZoneId, generatedAt)
    }
}

internal class M1ForecastRefreshSource(
    private val engine: M1ForecastEngine,
) : ForecastRefreshSource {
    override suspend fun forecast(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        timeZoneId: String,
        generatedAt: Instant,
    ): ForecastRefreshSourceResult =
        prepareForecast(coordinate, elevationMeters, timeZoneId, generatedAt).invoke()

    override suspend fun prepareForecast(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        timeZoneId: String,
        generatedAt: Instant,
    ): (suspend () -> ForecastRefreshSourceResult) {
        val combine = engine.prepareForecast(coordinate, elevationMeters, timeZoneId, generatedAt)
        return { mapResult(combine()) }
    }

    private fun mapResult(result: M1ForecastEngineResult): ForecastRefreshSourceResult = when (result) {
        is M1ForecastEngineResult.Available -> ForecastRefreshSourceResult.Available(
            forecast = result.forecast,
            sourceForecasts = result.sourceForecasts,
            failedSources = result.failedSources.map { identity ->
                ForecastSourceIdentity(identity.provider, identity.modelFamily)
            },
            degraded = result.failedSources.isNotEmpty(),
        )

        is M1ForecastEngineResult.Unavailable -> ForecastRefreshSourceResult.Unavailable
    }
}

internal class ForecastFreshnessPolicy(
    private val freshFor: Duration = DEFAULT_FRESH_DURATION,
) {
    init {
        require(!freshFor.isNegative && !freshFor.isZero) {
            "Forecast freshness duration must be positive"
        }
    }

    fun classify(
        forecast: FusedForecast,
        now: Instant,
    ): ForecastFreshness {
        val horizonEnd = forecast.hourly.last().weather.time
        if (now.isAfter(horizonEnd)) return ForecastFreshness.EXPIRED

        val age = if (now.isBefore(forecast.generatedAt)) {
            Duration.ZERO
        } else {
            Duration.between(forecast.generatedAt, now)
        }
        return if (age < freshFor) {
            ForecastFreshness.FRESH
        } else {
            ForecastFreshness.STALE
        }
    }

    fun nextTransitionDelay(
        forecast: FusedForecast,
        now: Instant,
    ): Duration? {
        val expiryAt = forecast.hourly.last().weather.time.plusNanos(1)
        val transitionAt = when (classify(forecast, now)) {
            ForecastFreshness.FRESH -> minOf(
                forecast.generatedAt.plus(freshFor),
                expiryAt,
            )
            ForecastFreshness.STALE -> expiryAt
            ForecastFreshness.EXPIRED -> return null
        }
        return Duration.between(now, transitionAt).takeIf { !it.isNegative && !it.isZero }
            ?: Duration.ofNanos(1)
    }
}

internal class DefaultForecastRepository(
    private val store: ForecastSnapshotStore,
    private val refreshSource: ForecastRefreshSource,
    private val clock: Clock = Clock.systemUTC(),
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val freshnessPolicy: ForecastFreshnessPolicy = ForecastFreshnessPolicy(),
    private val waitForFreshnessTransition: suspend (Duration) -> Unit = { duration ->
        delay(duration.toMillis().coerceAtLeast(1L))
    },
    private val refreshMutex: Mutex = Mutex(),
    private val diagnosticRecorder: RefreshDiagnosticRecorder? = null,
    private val foregroundSource: ForecastRefreshSource? = null,
    private val maintenance: M4VerificationMaintenance? = null,
    private val busyForegroundSource: ForecastRefreshSource? = null,
    private val deliveredRunArchive: M4DeliveredRunArchive? = null,
    private val insertionJournal: HistoryInsertionJournal? = null,
) : ForecastRepository {
    private val freshnessRevision = MutableStateFlow(0L)

    override fun observe(coordinate: ForecastCoordinate): Flow<ForecastCacheState?> =
        combine(
            store.observe(coordinate),
            freshnessRevision,
        ) { stored, _ -> stored }
            .flatMapLatest { stored ->
                if (stored == null) {
                    flowOf<ForecastCacheState?>(null)
                } else {
                    flow {
                        while (true) {
                            val now = clock.instant()
                            emit(
                                ForecastCacheState(
                                    forecast = stored.forecast,
                                    freshness = freshnessPolicy.classify(stored.forecast, now),
                                    sourceForecasts = stored.sourceForecasts,
                                    failedSources = stored.failedSources.map { identity ->
                                        ForecastSourceIdentity(identity.provider, identity.modelFamily)
                                    },
                                ),
                            )
                            val delayUntilTransition =
                                freshnessPolicy.nextTransitionDelay(stored.forecast, now) ?: break
                            waitForFreshnessTransition(delayUntilTransition)
                        }
                    }
                }
            }
            .distinctUntilChanged()

    override suspend fun refresh(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        timeZoneId: String,
    ): ForecastRefreshResult = refreshWithReceipt(coordinate, elevationMeters, timeZoneId).outcome

    override suspend fun refreshWithReceipt(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        timeZoneId: String,
    ): ForecastRefreshReceipt = try {
        val started = System.nanoTime()
        refreshMutex.withLock {
            val lockWait = elapsedMillis(started)
            withContext(ioDispatcher) {
                diagnosticRecorder?.startForeground()
                try {
                    val receipt = if (maintenance != null && foregroundSource != null) {
                        // Establish the evidence boundary before choosing the issue timestamp.
                        maintenance.tryExclusive {
                            refreshOnce(coordinate, elevationMeters, timeZoneId, foregroundSource, lockWait)
                        } ?: refreshOnce(
                            coordinate, elevationMeters, timeZoneId,
                            requireNotNull(busyForegroundSource), lockWait, evidenceBusy = true,
                        )
                    } else {
                        refreshOnce(coordinate, elevationMeters, timeZoneId, foregroundSource, lockWait)
                    }
                    diagnosticRecorder?.finishForeground()
                    receipt
                } finally {
                    diagnosticRecorder?.discardForeground()
                }
            }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        ForecastRefreshReceipt(ForecastRefreshResult.Failed)
    } catch (_: LinkageError) {
        ForecastRefreshReceipt(ForecastRefreshResult.Failed)
    } finally {
        freshnessRevision.update { revision -> revision + 1L }
    }

    override suspend fun catchUpVerification(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        timeZoneId: String,
    ) {
        val worker = maintenance ?: return
        withContext(ioDispatcher) {
            val attempt = AutomaticHistoryAttempt(clock.instant())
            try {
                val ran = worker.catchUp(
                    coordinate, elevationMeters, timeZoneId, attempt.at,
                    onInserted = { inserted ->
                        attempt.recordInserted(inserted)
                        insertionJournal?.record(HistoryInsertionPath.AUTOMATIC, inserted)
                    },
                    onCount = attempt::recordCount,
                )
                attempt.result = if (!ran) AutomaticHistoryResult.BUSY
                    else if (attempt.inserted > 0) AutomaticHistoryResult.INSERTED
                    else AutomaticHistoryResult.NO_NEW_RUNS
            } catch (cancelled: CancellationException) {
                attempt.result = AutomaticHistoryResult.CANCELLED
                throw cancelled
            } catch (_: Exception) {
                attempt.result = AutomaticHistoryResult.FAILED
            } catch (_: LinkageError) {
                attempt.result = AutomaticHistoryResult.FAILED
            } finally {
                insertionJournal?.finish(attempt)
            }
        }
    }

    override suspend fun passiveReport(): String = withContext(ioDispatcher) {
        (insertionJournal?.report() ?: "History attribution: unavailable\n") +
            (diagnosticRecorder?.foregroundSourceText() ?: "")
    }

    override suspend fun diagnose(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        timeZoneId: String,
    ): ForecastDiagnosticReport? =
        if (maintenance != null) {
            maintenance.exclusive { diagnoseOnce(coordinate, elevationMeters, timeZoneId) }
        } else {
            diagnoseOnce(coordinate, elevationMeters, timeZoneId)
        }

    private suspend fun diagnoseOnce(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        timeZoneId: String,
    ): ForecastDiagnosticReport? {
        val recorder = diagnosticRecorder ?: return null
        return refreshMutex.withLock {
            recorder.start()
            val started = System.nanoTime()
            try {
                val outcome = try {
                    withContext(ioDispatcher) {
                        refreshOnce(coordinate, elevationMeters, timeZoneId).outcome
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    ForecastRefreshResult.Failed
                } catch (_: LinkageError) {
                    ForecastRefreshResult.Failed
                }
                recorder.refreshTiming(ForecastDiagnosticTiming.REFRESH_TOTAL, (System.nanoTime() - started) / 1_000_000L)
                recorder.finish(outcome, clock.instant())
            } finally {
                recorder.discard()
                freshnessRevision.update { revision -> revision + 1L }
            }
        }
    }

    private suspend fun refreshOnce(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        timeZoneId: String,
        measuredSource: ForecastRefreshSource? = null,
        lockWait: Long = 0,
        evidenceBusy: Boolean = false,
    ): ForecastRefreshReceipt {
        val timings = ConcurrentHashMap<ForegroundRefreshStage, Long>()
        val source = measuredSource ?: refreshSource
        val measuring = measuredSource != null
        if (measuring) timings[ForegroundRefreshStage.LOCK_WAIT] = lockWait
        val generatedAt = clock.instant()
        val result = if (measuring) {
            source.forecastMeasured(coordinate, elevationMeters, timeZoneId, generatedAt) { stage, ms ->
                timings[stage] = ms.coerceIn(0L, 3_600_000L)
            }
        } else {
            source.forecast(coordinate, elevationMeters, timeZoneId, generatedAt)
        }
        return when (result) {
            is ForecastRefreshSourceResult.Available -> {
                val writeStarted = System.nanoTime()
                store.replace(
                    coordinate = coordinate,
                    forecast = result.forecast,
                    sourceForecasts = result.sourceForecasts,
                    failedSources = result.failedSources.map { identity ->
                        StoredForecastSourceIdentity(
                            provider = identity.provider,
                            modelFamily = identity.modelFamily,
                        )
                    },
                )
                if (measuring) timings[ForegroundRefreshStage.CACHE_WRITE] = elapsedMillis(writeStarted)
                deliveredRunArchive?.let { archive ->
                    val capture = archive.capture(coordinate, result.sourceForecasts, clock.instant())
                    insertionJournal?.record(
                        if (measuring) HistoryInsertionPath.DELIVERY else HistoryInsertionPath.DIAGNOSTIC,
                        capture.inserted,
                    )
                    diagnosticRecorder?.m4DeliveredRunResults(capture)
                }
                ForecastRefreshReceipt(
                    outcome = if (result.degraded) {
                        ForecastRefreshResult.UpdatedWithDegradation
                    } else {
                        ForecastRefreshResult.Updated
                    },
                    generatedAt = result.forecast.generatedAt,
                    foregroundTimingsMillis = timings.toMap(),
                    foregroundEvidenceBusy = evidenceBusy,
                )
            }

            ForecastRefreshSourceResult.Unavailable -> ForecastRefreshReceipt(ForecastRefreshResult.Unavailable)
        }
    }

    private fun elapsedMillis(started: Long): Long =
        ((System.nanoTime() - started) / 1_000_000L).coerceIn(0L, 3_600_000L)
}
