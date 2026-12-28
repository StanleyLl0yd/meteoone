package com.sl.meteoone.forecast.repository

import com.sl.meteoone.core.database.ForecastSnapshotStore
import com.sl.meteoone.core.database.ForecastVerificationHistoryStore
import com.sl.meteoone.core.database.StoredVerificationForecastRun
import com.sl.meteoone.core.database.StoredForecastSnapshot
import com.sl.meteoone.core.database.StoredForecastSourceIdentity
import com.sl.meteoone.core.model.ForecastCoordinate
import com.sl.meteoone.core.model.ForecastLocation
import com.sl.meteoone.core.model.ForecastOrigin
import com.sl.meteoone.core.model.ForecastProvider
import com.sl.meteoone.core.model.FusedForecast
import com.sl.meteoone.core.model.FusedHourlyForecast
import com.sl.meteoone.core.model.HourlyWeatherPoint
import com.sl.meteoone.core.model.ModelAgreement
import com.sl.meteoone.core.model.ModelFamily
import com.sl.meteoone.core.model.SourceForecast
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin

class ForecastRepositoryTest {
    private val coordinate = ForecastCoordinate(latitude = 59.9, longitude = 30.3)
    private val generatedAt = Instant.parse("2026-09-15T20:00:00Z")
    private val clock = Clock.fixed(generatedAt, ZoneOffset.UTC)

    @Test
    fun cancelledProgressiveRefreshCannotReplaceLaterPublication() = runBlocking {
        val store = FakeStore(versioned = true)
        val preview = available(forecast(temperatureC = 8.0))
        val final = available(forecast(temperatureC = 12.0))
        val entered = CompletableDeferred<Unit>()
        var attempts = 0
        val source = object : ForecastRefreshSource {
            override suspend fun forecast(coordinate: ForecastCoordinate, elevationMeters: Int?, timeZoneId: String, generatedAt: Instant) = final
            override suspend fun forecastProgressively(
                coordinate: ForecastCoordinate, elevationMeters: Int?, timeZoneId: String, generatedAt: Instant,
                onTiming: (ForegroundRefreshStage, Long) -> Unit,
                onPartial: suspend (ForecastRefreshSourceResult.Available) -> Unit,
            ): ForecastRefreshSourceResult {
                if (++attempts == 1) {
                    onPartial(preview)
                    entered.complete(Unit)
                    awaitCancellation()
                }
                return final
            }
        }
        val repo = DefaultForecastRepository(store, source, clock = clock, foregroundSource = source)
        val first = launch { repo.refresh(coordinate, null, "UTC") }
        withTimeout(5_000) {
            entered.await()
            first.cancelAndJoin()
            assertEquals(ForecastRefreshResult.Updated, repo.refresh(coordinate, null, "UTC"))
        }
        assertEquals(listOf(true, false), store.publications)
        assertEquals(final.forecast, store.read(coordinate)?.forecast)
    }

    @Test
    fun oneFamilyPreliminaryIsVisibleWithoutCacheButPreservesUsableCache() = runBlocking {
        val preview = available(forecast(temperatureC = 8.0))
        val final = available(forecast(temperatureC = 12.0))
        for (initial in listOf(null, forecast(temperatureC = 3.0))) {
            val store = FakeStore(initial = initial, versioned = true)
            val source = object : ForecastRefreshSource {
                override suspend fun forecast(coordinate: ForecastCoordinate, elevationMeters: Int?, timeZoneId: String, generatedAt: Instant) = final
                override suspend fun forecastProgressively(
                    coordinate: ForecastCoordinate, elevationMeters: Int?, timeZoneId: String, generatedAt: Instant,
                    onTiming: (ForegroundRefreshStage, Long) -> Unit,
                    onPartial: suspend (ForecastRefreshSourceResult.Available) -> Unit,
                ): ForecastRefreshSourceResult {
                    onPartial(preview)
                    assertEquals(if (initial == null) true else null, store.read(coordinate)?.publication?.preliminary)
                    assertEquals(initial ?: preview.forecast, store.read(coordinate)?.forecast)
                    return final
                }
            }
            val repo = DefaultForecastRepository(store, source, clock = clock, foregroundSource = source)
            val receipt = repo.refreshWithReceipt(coordinate, null, "UTC")
            assertEquals(ForecastRefreshResult.Updated, receipt.outcome)
            assertEquals(initial != null, receipt.hadUsableCache)
            assertEquals(final.forecast, store.read(coordinate)?.forecast)
            assertEquals(if (initial == null) listOf(true, false) else listOf(false), store.publications)
        }
    }

    @Test
    fun warmCachePublishesOneCompleteNormalizedPreviewBeforeOfficialCompletion() = runBlocking {
        val old = forecast(temperatureC = 3.0, horizonHours = 72)
        val store = FakeStore(initial = old, versioned = true)
        val warm = forecast(temperatureC = 8.0, horizonHours = 72)
        val normalized = listOf(ModelFamily.NOAA_GFS, ModelFamily.ECMWF_IFS, ModelFamily.DWD_ICON).map {
            sourceForecast(ForecastProvider.OPEN_METEO, it, 8.0, horizonHours = 72)
        }
        val final = available(forecast(temperatureC = 12.0, horizonHours = 72), normalized)
        val source = object : ForecastRefreshSource {
            override suspend fun forecast(coordinate: ForecastCoordinate, elevationMeters: Int?, timeZoneId: String, generatedAt: Instant) = final
            override suspend fun forecastProgressively(
                coordinate: ForecastCoordinate, elevationMeters: Int?, timeZoneId: String, generatedAt: Instant,
                onTiming: (ForegroundRefreshStage, Long) -> Unit,
                onPartial: suspend (ForecastRefreshSourceResult.Available) -> Unit,
            ): ForecastRefreshSourceResult {
                onPartial(available(warm, normalized.take(2)))
                assertEquals(old, store.read(coordinate)?.forecast)
                onPartial(available(warm, normalized.take(2) + sourceForecast(ForecastProvider.OPEN_METEO, ModelFamily.DWD_ICON, 8.0)))
                assertEquals(old, store.read(coordinate)?.forecast)
                onPartial(available(warm, normalized))
                val published = requireNotNull(store.read(coordinate))
                assertEquals(warm, published.forecast)
                assertEquals(true, published.publication?.preliminary)
                assertEquals(normalized, published.sourceForecasts)
                onPartial(available(warm, normalized + sourceForecast(ForecastProvider.NOAA_NOMADS, ModelFamily.NOAA_GFS, 8.0)))
                assertEquals(listOf(true), store.publications)
                return final
            }
        }
        val repo = DefaultForecastRepository(store, source, clock = clock, foregroundSource = source)
        val receipt = repo.refreshWithReceipt(coordinate, null, "UTC")
        assertEquals(ForecastRefreshResult.Updated, receipt.outcome)
        assertEquals(true, receipt.hadUsableCache)
        assertTrue(ForegroundRefreshStage.FIRST_USABLE_PUBLICATION in receipt.foregroundTimingsMillis)
        assertEquals(listOf(true, false), store.publications)
        assertEquals(final.forecast, store.read(coordinate)?.forecast)
    }

    @Test
    fun passiveReportDoesNotRefreshOrReplaceCache() = runBlocking {
        val store = FakeStore(initial = forecast(temperatureC = 8.0))
        val preferences = TestHistoryPreferences()
        val journal = HistoryInsertionJournal(preferences.value)
        journal.record(HistoryInsertionPath.DELIVERY, 1)
        journal.record(HistoryInsertionPath.AUTOMATIC, 3)
        journal.record(HistoryInsertionPath.DIAGNOSTIC, 2)
        val attempt = AutomaticHistoryAttempt(generatedAt)
        attempt.recordCount(20)
        attempt.recordInserted(3)
        attempt.recordCount(23)
        attempt.result = AutomaticHistoryResult.INSERTED
        journal.finish(attempt)
        val writesBefore = preferences.writes
        val repository = DefaultForecastRepository(
            store = store,
            refreshSource = ForecastRefreshSource { _, _, _, _ ->
                error("passive reporting must not call a forecast source")
            },
            insertionJournal = HistoryInsertionJournal(preferences.value),
        )
        val first = repository.passiveReport()
        assertTrue(first.contains("M4 DELIVERY: 1"))
        assertTrue(first.contains("M4 AUTOMATIC: 3"))
        assertTrue(first.contains("M4 DIAGNOSTIC: 2"))
        assertTrue(first.contains("windowBefore=20 windowAfter=23 inserted=3 result=INSERTED"))
        assertEquals(first, repository.passiveReport())
        assertEquals(writesBefore, preferences.writes)
        assertEquals(0, store.replaceCount)
    }

    @Test
    fun observesCachedForecastBeforeAnyRefresh() = runBlocking {
        val cached = forecast(temperatureC = 8.0)
        val store = FakeStore(initial = cached)
        val repository = repository(store) { _, _, _, _ ->
            error("refresh source must not run while observing cache")
        }

        val state = requireNotNull(repository.observe(coordinate).first())
        assertEquals(cached, state.forecast)
        assertEquals(ForecastFreshness.FRESH, state.freshness)
        assertFalse(state.shouldRefresh)
        assertEquals(0, store.replaceCount)
    }

    @Test
    fun successfulRefreshPublishesForecastAndEvidenceOnlyThroughStore() = runBlocking {
        val old = forecast(temperatureC = 8.0)
        val fresh = forecast(temperatureC = 12.0)
        val sourceForecast = sourceForecast(ForecastProvider.OPEN_METEO, ModelFamily.ECMWF_IFS, 11.0)
        val failed = ForecastSourceIdentity(ForecastProvider.DWD_OPEN_DATA, ModelFamily.DWD_ICON)
        val store = FakeStore(initial = old)
        var observedGeneratedAt: Instant? = null
        val repository = repository(store) { _, _, _, sourceGeneratedAt ->
            observedGeneratedAt = sourceGeneratedAt
            available(
                forecast = fresh,
                sourceForecasts = listOf(sourceForecast),
                failedSources = listOf(failed),
                degraded = true,
            )
        }

        assertEquals(
            ForecastRefreshReceipt(ForecastRefreshResult.UpdatedWithDegradation, fresh.generatedAt),
            repository.refreshWithReceipt(coordinate, elevationMeters = 12, timeZoneId = "Europe/Moscow"),
        )
        assertEquals(generatedAt, observedGeneratedAt)
        assertEquals(fresh, store.lastReplacement)
        assertEquals(listOf(sourceForecast), store.lastSourceForecasts)
        assertEquals(
            listOf(StoredForecastSourceIdentity(failed.provider, failed.modelFamily)),
            store.lastFailedSources,
        )
        val state = requireNotNull(repository.observe(coordinate).first())
        assertEquals(fresh, state.forecast)
        assertEquals(listOf(sourceForecast), state.sourceForecasts)
        assertEquals(listOf(failed), state.failedSources)
    }

    @Test
    fun ordinaryRefreshPublishesWithoutFullHistoricalPathAndReportsSameOperationStages() = runBlocking {
        val fresh = forecast(temperatureC = 12.0)
        val store = FakeStore()
        val recorder = RefreshDiagnosticRecorder()
        var diagnosticCalls = 0
        var ordinaryCalls = 0
        val fullSource = ForecastRefreshSource { _, _, _, _ ->
            diagnosticCalls++
            available(forecast = fresh)
        }
        val foregroundSource = object : ForecastRefreshSource {
            override suspend fun forecast(
                coordinate: ForecastCoordinate,
                elevationMeters: Int?,
                timeZoneId: String,
                generatedAt: Instant,
            ): ForecastRefreshSourceResult = error("Expected measured foreground path")

            override suspend fun forecastMeasured(
                coordinate: ForecastCoordinate,
                elevationMeters: Int?,
                timeZoneId: String,
                generatedAt: Instant,
                onTiming: (ForegroundRefreshStage, Long) -> Unit,
            ): ForecastRefreshSourceResult {
                ordinaryCalls++
                onTiming(ForegroundRefreshStage.LOCAL_EVIDENCE, 11)
                onTiming(ForegroundRefreshStage.FORECAST_ACQUISITION, 22)
                onTiming(ForegroundRefreshStage.FUSION, 3)
                return available(forecast = fresh)
            }
        }
        val repository = DefaultForecastRepository(
            store = store,
            refreshSource = fullSource,
            clock = clock,
            ioDispatcher = Dispatchers.Unconfined,
            diagnosticRecorder = recorder,
            foregroundSource = foregroundSource,
        )

        val receipt = withTimeout(5_000) { repository.refreshWithReceipt(coordinate, null, "UTC") }
        assertEquals(ForecastRefreshResult.Updated, receipt.outcome)
        assertEquals(fresh.generatedAt, receipt.generatedAt)
        assertEquals(fresh, repository.observe(coordinate).first()?.forecast)
        assertEquals(1, ordinaryCalls)
        assertEquals(0, diagnosticCalls)
        assertEquals(11L, receipt.foregroundTimingsMillis[ForegroundRefreshStage.LOCAL_EVIDENCE])
        assertEquals(22L, receipt.foregroundTimingsMillis[ForegroundRefreshStage.FORECAST_ACQUISITION])
        assertEquals(3L, receipt.foregroundTimingsMillis[ForegroundRefreshStage.FUSION])
        assertEquals(ForegroundRefreshStage.entries.toSet() - ForegroundRefreshStage.FIRST_USABLE_PUBLICATION, receipt.foregroundTimingsMillis.keys)
        assertEquals(ForecastRefreshResult.Updated, repository.diagnose(coordinate, null, "UTC")?.refreshOutcome)
        assertEquals(1, diagnosticCalls)
        assertEquals(1, ordinaryCalls)
    }

    @Test
    fun currentSnapshotCommitsWhileHistoricalCatchUpIsSuspendedAndDoesNotWaitForItsLock() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val backingHistory = FakeHistoryStore()
        val history = object : ForecastVerificationHistoryStore by backingHistory {
            override suspend fun readSince(
                coordinate: ForecastCoordinate,
                modelRunFromInclusive: Instant,
            ): List<StoredVerificationForecastRun> {
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        val maintenance = M4VerificationMaintenance(M4VerificationEvidenceCoordinator(
            historyStore = history,
            observationStore = FakeObservationStore(),
            exactRunSource = M4ExactRunSource { _, _, _, _, _, _ -> error("Cancelled catch-up acquired runs") },
            stationCandidateSource = M4StationCandidateSource { _, _, _, _ -> error("Unexpected catalog") },
            observationSource = M4ObservationSource { _, _, _ -> error("Unexpected observations") },
        ))
        val store = FakeStore()
        val fresh = forecast(temperatureC = 12.0)
        var localCalls = 0
        var busyCalls = 0
        val repository = DefaultForecastRepository(
            store = store,
            refreshSource = ForecastRefreshSource { _, _, _, _ -> error("Ordinary refresh used full path") },
            clock = clock,
            ioDispatcher = Dispatchers.Unconfined,
            foregroundSource = ForecastRefreshSource { _, _, _, _ ->
                localCalls++
                available(forecast = fresh)
            },
            busyForegroundSource = ForecastRefreshSource { _, _, _, _ ->
                busyCalls++
                available(forecast = fresh)
            },
            maintenance = maintenance,
        )

        val worker = async { repository.catchUpVerification(coordinate, null, "UTC") }
        try {
            withTimeout(5_000) {
                entered.await()
                val receipt = repository.refreshWithReceipt(coordinate, null, "UTC")
                assertEquals(ForecastRefreshResult.Updated, receipt.outcome)
                assertTrue(receipt.foregroundEvidenceBusy)
                assertEquals(fresh, repository.observe(coordinate).first()?.forecast)
                assertEquals(1, store.replaceCount)
                assertEquals(1, busyCalls)
                assertEquals(0, localCalls)
            }
        } finally {
            worker.cancelAndJoin()
        }
        withTimeout(5_000) {
            val next = repository.refreshWithReceipt(coordinate, null, "UTC")
            assertEquals(ForecastRefreshResult.Updated, next.outcome)
            assertFalse(next.foregroundEvidenceBusy)
            assertEquals(1, localCalls)
            assertEquals(1, busyCalls)
            assertEquals(2, store.replaceCount)
            assertEquals(0, backingHistory.archiveCalls)
        }
    }

    @Test
    fun degradedSuccessfulRefreshIsReportedSeparately() = runBlocking {
        val fresh = forecast(temperatureC = 12.0)
        val repository = repository(FakeStore()) { _, _, _, _ ->
            available(forecast = fresh, degraded = true)
        }

        assertEquals(
            ForecastRefreshResult.UpdatedWithDegradation,
            repository.refresh(coordinate, elevationMeters = null, timeZoneId = "UTC"),
        )
    }

    @Test
    fun unavailableRefreshPreservesCachedForecastAndEvidence() = runBlocking {
        val cached = forecast(temperatureC = 8.0)
        val source = sourceForecast(ForecastProvider.OPEN_METEO, ModelFamily.NOAA_GFS, 7.0)
        val failed = StoredForecastSourceIdentity(ForecastProvider.ECMWF_OPEN_DATA, ModelFamily.ECMWF_IFS)
        val store = FakeStore(initial = cached, initialSources = listOf(source), initialFailed = listOf(failed))
        val repository = repository(store) { _, _, _, _ -> ForecastRefreshSourceResult.Unavailable }

        assertEquals(
            ForecastRefreshResult.Unavailable,
            repository.refresh(coordinate, elevationMeters = null, timeZoneId = "UTC"),
        )
        assertEquals(0, store.replaceCount)
        val state = requireNotNull(repository.observe(coordinate).first())
        assertEquals(cached, state.forecast)
        assertEquals(listOf(source), state.sourceForecasts)
        assertEquals(
            listOf(ForecastSourceIdentity(failed.provider, failed.modelFamily)),
            state.failedSources,
        )
    }

    @Test
    fun sourceFailurePreservesCachedForecast() = runBlocking {
        val cached = forecast(temperatureC = 8.0)
        val store = FakeStore(initial = cached)
        val repository = repository(store) { _, _, _, _ -> error("network execution failed") }

        assertEquals(
            ForecastRefreshResult.Failed,
            repository.refresh(coordinate, elevationMeters = null, timeZoneId = "UTC"),
        )
        assertEquals(0, store.replaceCount)
        assertEquals(cached, repository.observe(coordinate).first()?.forecast)
    }

    @Test
    fun failedPersistenceDoesNotPublishNetworkForecastOrEvidence() = runBlocking {
        val cached = forecast(temperatureC = 8.0)
        val cachedSource = sourceForecast(ForecastProvider.OPEN_METEO, ModelFamily.NOAA_GFS, 8.0)
        val fresh = forecast(temperatureC = 12.0)
        val freshSource = sourceForecast(ForecastProvider.OPEN_METEO, ModelFamily.ECMWF_IFS, 12.0)
        val store = FakeStore(
            initial = cached,
            initialSources = listOf(cachedSource),
            failReplace = true,
        )
        val repository = repository(store) { _, _, _, _ ->
            available(forecast = fresh, sourceForecasts = listOf(freshSource))
        }

        assertEquals(
            ForecastRefreshReceipt(ForecastRefreshResult.Failed),
            repository.refreshWithReceipt(coordinate, elevationMeters = null, timeZoneId = "UTC"),
        )
        val state = requireNotNull(repository.observe(coordinate).first())
        assertEquals(cached, state.forecast)
        assertEquals(listOf(cachedSource), state.sourceForecasts)
    }

    @Test
    fun networkForecastIsNotDirectlyEmittedByRepository() = runBlocking {
        val cached = forecast(temperatureC = 8.0)
        val fresh = forecast(temperatureC = 12.0)
        val store = FakeStore(initial = cached, publishReplacement = false)
        val repository = repository(store) { _, _, _, _ -> available(forecast = fresh) }

        assertEquals(
            ForecastRefreshResult.Updated,
            repository.refresh(coordinate, elevationMeters = null, timeZoneId = "UTC"),
        )
        assertEquals(fresh, store.lastReplacement)
        assertEquals(cached, repository.observe(coordinate).first()?.forecast)
    }

    @Test
    fun failedRefreshReevaluatesFreshnessWithoutReplacingCache() = runBlocking {
        val cached = forecast(temperatureC = 8.0, horizonHours = 6)
        val mutableClock = MutableClock(generatedAt)
        val store = FakeStore(initial = cached)
        val repository = repository(store = store, clock = mutableClock) { _, _, _, _ ->
            ForecastRefreshSourceResult.Unavailable
        }
        val firstObserved = CompletableDeferred<Unit>()
        val observed = mutableListOf<ForecastCacheState?>()
        val collector = launch {
            repository.observe(coordinate).collect { state ->
                observed += state
                if (observed.size == 1) firstObserved.complete(Unit)
                if (observed.size == 2) return@collect
            }
        }

        firstObserved.await()
        assertEquals(ForecastFreshness.FRESH, observed.single()?.freshness)
        mutableClock.now = generatedAt.plus(Duration.ofHours(3))
        assertEquals(
            ForecastRefreshResult.Unavailable,
            repository.refresh(coordinate, elevationMeters = null, timeZoneId = "UTC"),
        )
        while (observed.size < 2) delay(1)
        collector.cancel()

        assertEquals(
            listOf(ForecastFreshness.FRESH, ForecastFreshness.STALE),
            observed.take(2).map { it?.freshness },
        )
        assertEquals(cached, observed[1]?.forecast)
        assertEquals(0, store.replaceCount)
    }

    @Test
    fun observedCacheAdvancesFreshnessAtTimeBoundariesWithoutRefresh() = runBlocking {
        val cached = forecast(temperatureC = 8.0, horizonHours = 6)
        val mutableClock = MutableClock(generatedAt)
        val waits = Channel<Duration>(capacity = Channel.UNLIMITED)
        val releases = Channel<Unit>(capacity = Channel.UNLIMITED)
        val repository = DefaultForecastRepository(
            store = FakeStore(initial = cached),
            refreshSource = ForecastRefreshSource { _, _, _, _ ->
                error("refresh source must not run while freshness advances")
            },
            clock = mutableClock,
            ioDispatcher = Dispatchers.Unconfined,
            waitForFreshnessTransition = { duration ->
                waits.send(duration)
                releases.receive()
            },
        )
        val observed = mutableListOf<ForecastFreshness>()
        val collector = launch {
            repository.observe(coordinate)
                .take(3)
                .collect { state -> observed += requireNotNull(state).freshness }
        }

        assertEquals(Duration.ofHours(3), waits.receive())
        assertEquals(listOf(ForecastFreshness.FRESH), observed)

        mutableClock.now = generatedAt.plus(Duration.ofHours(3))
        releases.send(Unit)
        assertEquals(Duration.ofHours(3).plusNanos(1), waits.receive())
        assertEquals(
            listOf(ForecastFreshness.FRESH, ForecastFreshness.STALE),
            observed,
        )

        mutableClock.now = generatedAt.plus(Duration.ofHours(6)).plusNanos(1)
        releases.send(Unit)
        collector.join()
        assertEquals(
            listOf(
                ForecastFreshness.FRESH,
                ForecastFreshness.STALE,
                ForecastFreshness.EXPIRED,
            ),
            observed,
        )
    }

    @Test
    fun concurrentRefreshesAreSerialized() = runBlocking {
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondCallerStarted = CountDownLatch(1)
        val calls = AtomicInteger()
        val active = AtomicInteger()
        val maxActive = AtomicInteger()
        val source = ForecastRefreshSource { _, _, _, _ ->
            val call = calls.incrementAndGet()
            val nowActive = active.incrementAndGet()
            maxActive.updateAndGet { current -> maxOf(current, nowActive) }
            try {
                if (call == 1) {
                    firstEntered.countDown()
                    check(releaseFirst.await(5, TimeUnit.SECONDS)) { "first refresh was not released" }
                }
                available(forecast = forecast(temperatureC = 10.0 + call))
            } finally {
                active.decrementAndGet()
            }
        }
        val repository = DefaultForecastRepository(
            store = FakeStore(),
            refreshSource = source,
            clock = clock,
            ioDispatcher = Dispatchers.Default,
        )

        val first = async(Dispatchers.Default) {
            repository.refresh(coordinate, elevationMeters = null, timeZoneId = "UTC")
        }
        assertTrue(firstEntered.await(5, TimeUnit.SECONDS))
        val second = async(Dispatchers.Default) {
            secondCallerStarted.countDown()
            repository.refresh(coordinate, elevationMeters = null, timeZoneId = "UTC")
        }
        assertTrue(secondCallerStarted.await(5, TimeUnit.SECONDS))
        delay(100)
        assertEquals(1, calls.get(), "second source call entered before first refresh completed")

        releaseFirst.countDown()
        assertEquals(ForecastRefreshResult.Updated, first.await())
        assertEquals(ForecastRefreshResult.Updated, second.await())
        assertEquals(2, calls.get())
        assertEquals(1, maxActive.get())
    }

    @Test
    fun cancellationIsNotConvertedIntoRefreshFailure() {
        val repository = repository(FakeStore()) { _, _, _, _ ->
            throw CancellationException("cancelled")
        }

        assertFailsWith<CancellationException> {
            runBlocking {
                repository.refresh(coordinate, elevationMeters = null, timeZoneId = "UTC")
            }
        }
    }

    @Test
    fun committedOfficialRunsAreCapturedOnceWithoutHistoricalDownloads() = runBlocking {
        val history = FakeHistoryStore()
        val recorder = RefreshDiagnosticRecorder()
        val official = sourceForecast(ForecastProvider.NOAA_NOMADS, ModelFamily.NOAA_GFS, 11.0)
        val proxy = sourceForecast(ForecastProvider.OPEN_METEO, ModelFamily.ECMWF_IFS, 12.0)
            .let { it.copy(origin = it.origin.copy(modelRun = null)) }
        val past = sourceForecast(ForecastProvider.DWD_OPEN_DATA, ModelFamily.DWD_ICON, 13.0)
            .let { it.copy(hourly = listOf(hourly(generatedAt, 13.0))) }
        var delivered = official
        val repository = DefaultForecastRepository(
            store = FakeStore(),
            refreshSource = ForecastRefreshSource { _, _, _, _ ->
                available(forecast(12.0), listOf(delivered, proxy, past))
            },
            clock = clock,
            ioDispatcher = Dispatchers.Unconfined,
            diagnosticRecorder = recorder,
            deliveredRunArchive = M4DeliveredRunArchive(history),
        )

        val first = requireNotNull(repository.diagnose(coordinate, null, "UTC"))
        assertEquals(ForecastRefreshResult.Updated, first.refreshOutcome)
        assertEquals(ForecastM4DeliveredRunResults(inserted = 1, ineligible = 2), first.m4DeliveredRunResults)
        assertTrue(first.sanitizedText("0.4.11", "arm64-v8a").contains(
            "M4 delivered run results: inserted=1 retained=0 ineligible=2 failed=false",
        ))
        delivered = official.copy(hourly = listOf(hourly(generatedAt.plusSeconds(3600), 99.0)))
        val second = requireNotNull(repository.diagnose(coordinate, null, "UTC"))
        assertEquals(ForecastM4DeliveredRunResults(retained = 1, ineligible = 2), second.m4DeliveredRunResults)
        val stored = history.readSince(coordinate, generatedAt.minus(Duration.ofDays(1))).single()
        assertEquals(official.origin.modelRun, stored.modelRun)
        assertEquals(generatedAt, stored.firstCapturedAt)
        assertEquals(11.0, stored.hourly.single().temperatureC)
        assertEquals(1, history.archiveCalls)

        delivered = official.copy(origin = official.origin.copy(modelRun = generatedAt.minusSeconds(3600)))
        assertEquals(ForecastRefreshResult.Updated, repository.refresh(coordinate, null, "UTC"))
        assertEquals(2, history.readSince(coordinate, generatedAt.minus(Duration.ofDays(1))).size)
    }

    @Test
    fun deliveredArchiveFailureDoesNotInvalidateCommittedSnapshot() = runBlocking {
        val history = object : ForecastVerificationHistoryStore by FakeHistoryStore() {
            override suspend fun readSince(
                coordinate: ForecastCoordinate,
                modelRunFromInclusive: Instant,
            ): List<StoredVerificationForecastRun> = error("private diagnostic detail")
        }
        val fresh = forecast(12.0)
        val official = sourceForecast(ForecastProvider.NOAA_NOMADS, ModelFamily.NOAA_GFS, 11.0)
        val repository = DefaultForecastRepository(
            store = FakeStore(),
            refreshSource = ForecastRefreshSource { _, _, _, _ -> available(fresh, listOf(official)) },
            clock = clock,
            ioDispatcher = Dispatchers.Unconfined,
            diagnosticRecorder = RefreshDiagnosticRecorder(),
            deliveredRunArchive = M4DeliveredRunArchive(history),
        )

        val report = requireNotNull(repository.diagnose(coordinate, null, "UTC"))
        assertEquals(ForecastRefreshResult.Updated, report.refreshOutcome)
        assertEquals(ForecastM4DeliveredRunResults(failed = true), report.m4DeliveredRunResults)
        assertEquals(fresh, requireNotNull(repository.observe(coordinate).first()).forecast)
        assertFalse(report.sanitizedText("0.4.11", "arm64-v8a").contains("private diagnostic detail"))
    }

    @Test
    fun diagnosticRefreshIsOptInAndNeverCarriesEventsAcrossSessions() = runBlocking {
        val recorder = RefreshDiagnosticRecorder()
        var cancel = false
        val repository = DefaultForecastRepository(
            store = FakeStore(),
            refreshSource = ForecastRefreshSource { _, _, _, _ ->
                recorder.sourceResult(ForecastProvider.NOAA_NOMADS, ModelFamily.NOAA_GFS, true)
                recorder.nativeDecodeSucceeded(ForecastProvider.NOAA_NOMADS)
                if (cancel) throw CancellationException("cancelled diagnostic")
                ForecastRefreshSourceResult.Unavailable
            },
            clock = clock,
            ioDispatcher = Dispatchers.Unconfined,
            diagnosticRecorder = recorder,
        )

        assertEquals(ForecastRefreshResult.Unavailable, repository.refresh(coordinate, null, "UTC"))
        cancel = true
        assertFailsWith<CancellationException> {
            repository.diagnose(coordinate, null, "UTC")
        }
        cancel = false
        val report = requireNotNull(repository.diagnose(coordinate, null, "UTC"))
        assertEquals(ForecastRefreshResult.Unavailable, report.refreshOutcome)
        assertEquals(1, report.sources.size)
        assertEquals(1, report.sources.single().nativeDecodeSuccesses)
        assertTrue(report.sources.single().officialGribSelected)
        val second = requireNotNull(repository.diagnose(coordinate, null, "UTC"))
        assertEquals(1, second.sources.single().nativeDecodeSuccesses)
    }

    @Test
    fun diagnosticFailureDoesNotExposeExceptionDetails() = runBlocking {
        val recorder = RefreshDiagnosticRecorder()
        val repository = DefaultForecastRepository(
            store = FakeStore(),
            refreshSource = ForecastRefreshSource { _, _, _, _ ->
                recorder.m4Failure()
                error("private-coordinate=59.900001,30.300001")
            },
            clock = clock,
            ioDispatcher = Dispatchers.Unconfined,
            diagnosticRecorder = recorder,
        )
        val report = requireNotNull(repository.diagnose(coordinate, null, "UTC"))
        assertEquals(ForecastRefreshResult.Failed, report.refreshOutcome)
        assertTrue(report.m4Failed)
        assertFalse(report.sanitizedText("0.4.0", "arm64-v8a").contains("59.900001"))
    }

    private fun repository(
        store: ForecastSnapshotStore,
        clock: Clock = this.clock,
        source: ForecastRefreshSource,
    ): ForecastRepository = DefaultForecastRepository(
        store = store,
        refreshSource = source,
        clock = clock,
        ioDispatcher = Dispatchers.Unconfined,
    )

    private fun available(
        forecast: FusedForecast,
        sourceForecasts: List<SourceForecast> = emptyList(),
        failedSources: List<ForecastSourceIdentity> = emptyList(),
        degraded: Boolean = false,
    ) = ForecastRefreshSourceResult.Available(
        forecast = forecast,
        sourceForecasts = sourceForecasts,
        failedSources = failedSources,
        degraded = degraded,
    )

    private fun forecast(
        temperatureC: Double,
        horizonHours: Long = 1,
    ): FusedForecast = FusedForecast(
        location = location(),
        generatedAt = generatedAt,
        hourly = (1L..horizonHours).map { hour ->
            FusedHourlyForecast(
                weather = hourly(generatedAt.plus(Duration.ofHours(hour)), temperatureC),
                providerCount = 1,
                independentEvidenceCount = 1,
                agreement = ModelAgreement.INSUFFICIENT,
            )
        },
    )

    private fun sourceForecast(
        provider: ForecastProvider,
        modelFamily: ModelFamily,
        temperatureC: Double,
        horizonHours: Long = 1,
    ): SourceForecast = SourceForecast(
        origin = ForecastOrigin(
            provider = provider,
            modelFamily = modelFamily,
            modelRun = generatedAt.minus(Duration.ofHours(6)),
            generatedAt = generatedAt,
        ),
        location = location(),
        hourly = (1L..horizonHours).map { hour -> hourly(generatedAt.plus(Duration.ofHours(hour)), temperatureC) },
    )

    private fun location() = ForecastLocation(
        latitude = coordinate.latitude,
        longitude = coordinate.longitude,
        elevationMeters = 12,
        timeZoneId = "Europe/Moscow",
    )

    private fun hourly(time: Instant, temperatureC: Double) = HourlyWeatherPoint(
        time = time,
        temperatureC = temperatureC,
        feelsLikeC = null,
        dewPointC = null,
        humidityPercent = null,
        pressureSeaLevelHpa = null,
        windSpeedMps = null,
        windGustMps = null,
        windDirectionDegrees = null,
        precipitationMm = null,
        precipitationProbabilityPercent = null,
        cloudCoverPercent = null,
        visibilityMeters = null,
    )
}

class ForecastFreshnessPolicyTest {
    private val generatedAt = Instant.parse("2026-09-15T20:00:00Z")
    private val policy = ForecastFreshnessPolicy()

    @Test
    fun isFreshImmediatelyBeforeThreeHours() {
        assertEquals(
            ForecastFreshness.FRESH,
            policy.classify(forecast(horizonHours = 6), generatedAt.plus(Duration.ofHours(3)).minusNanos(1)),
        )
    }

    @Test
    fun becomesStaleExactlyAtThreeHours() {
        assertEquals(
            ForecastFreshness.STALE,
            policy.classify(forecast(horizonHours = 6), generatedAt.plus(Duration.ofHours(3))),
        )
    }

    @Test
    fun futureGeneratedAtFromClockSkewUsesZeroAge() {
        assertEquals(
            ForecastFreshness.FRESH,
            policy.classify(forecast(horizonHours = 6), generatedAt.minus(Duration.ofHours(2))),
        )
    }

    @Test
    fun horizonEndIsStillUsableAtExactTimestamp() {
        val forecast = forecast(horizonHours = 3)
        assertEquals(
            ForecastFreshness.STALE,
            policy.classify(forecast, forecast.hourly.last().weather.time),
        )
    }

    @Test
    fun becomesExpiredAfterFinalForecastTimestamp() {
        val forecast = forecast(horizonHours = 3)
        assertEquals(
            ForecastFreshness.EXPIRED,
            policy.classify(forecast, forecast.hourly.last().weather.time.plusNanos(1)),
        )
    }

    @Test
    fun staleAndExpiredStatesRequestRefresh() {
        val forecast = forecast(horizonHours = 6)
        assertFalse(ForecastCacheState(forecast, ForecastFreshness.FRESH).shouldRefresh)
        assertTrue(ForecastCacheState(forecast, ForecastFreshness.STALE).shouldRefresh)
        assertTrue(ForecastCacheState(forecast, ForecastFreshness.EXPIRED).shouldRefresh)
    }

    private fun forecast(horizonHours: Long): FusedForecast {
        val coordinate = ForecastCoordinate(59.9, 30.3)
        return FusedForecast(
            location = ForecastLocation(
                latitude = coordinate.latitude,
                longitude = coordinate.longitude,
                elevationMeters = null,
                timeZoneId = "UTC",
            ),
            generatedAt = generatedAt,
            hourly = (1L..horizonHours).map { hour ->
                FusedHourlyForecast(
                    weather = HourlyWeatherPoint(
                        time = generatedAt.plus(Duration.ofHours(hour)),
                        temperatureC = 10.0,
                        feelsLikeC = null,
                        dewPointC = null,
                        humidityPercent = null,
                        pressureSeaLevelHpa = null,
                        windSpeedMps = null,
                        windGustMps = null,
                        windDirectionDegrees = null,
                        precipitationMm = null,
                        precipitationProbabilityPercent = null,
                        cloudCoverPercent = null,
                        visibilityMeters = null,
                    ),
                    providerCount = 1,
                    independentEvidenceCount = 1,
                    agreement = ModelAgreement.INSUFFICIENT,
                )
            },
        )
    }
}

private class MutableClock(
    var now: Instant,
    private val zone: ZoneId = ZoneOffset.UTC,
) : Clock() {
    override fun getZone(): ZoneId = zone

    override fun withZone(zone: ZoneId): Clock = MutableClock(now, zone)

    override fun instant(): Instant = now
}

private class FakeStore(
    initial: FusedForecast? = null,
    initialSources: List<SourceForecast> = emptyList(),
    initialFailed: List<StoredForecastSourceIdentity> = emptyList(),
    private val failReplace: Boolean = false,
    private val publishReplacement: Boolean = true,
    private val versioned: Boolean = false,
) : ForecastSnapshotStore {
    private val state = MutableStateFlow(
        initial?.let { StoredForecastSnapshot(it, initialSources, initialFailed) },
    )

    var replaceCount: Int = 0
        private set
    var lastReplacement: FusedForecast? = null
        private set
    var lastSourceForecasts: List<SourceForecast> = emptyList()
        private set
    var lastFailedSources: List<StoredForecastSourceIdentity> = emptyList()
        private set

    override fun observe(coordinate: ForecastCoordinate): Flow<StoredForecastSnapshot?> = state

    override suspend fun read(coordinate: ForecastCoordinate): StoredForecastSnapshot? = state.value

    override val supportsPublications: Boolean get() = versioned
    val publications = mutableListOf<Boolean>()

    override suspend fun publish(
        coordinate: ForecastCoordinate, forecast: FusedForecast, sourceForecasts: List<SourceForecast>,
        failedSources: List<StoredForecastSourceIdentity>, publishedAt: Instant, preliminary: Boolean,
    ): com.sl.meteoone.core.database.StoredForecastPublication? {
        if (!versioned) return super.publish(coordinate, forecast, sourceForecasts, failedSources, publishedAt, preliminary)
        publications += preliminary
        val publication = com.sl.meteoone.core.database.StoredForecastPublication(publications.size.toLong(), publishedAt, preliminary)
        state.value = StoredForecastSnapshot(forecast, sourceForecasts, failedSources, publication)
        return publication
    }

    override suspend fun replace(
        coordinate: ForecastCoordinate,
        forecast: FusedForecast,
        sourceForecasts: List<SourceForecast>,
        failedSources: List<StoredForecastSourceIdentity>,
    ) {
        replaceCount += 1
        lastReplacement = forecast
        lastSourceForecasts = sourceForecasts
        lastFailedSources = failedSources
        if (failReplace) error("persistence failed")
        if (publishReplacement) {
            state.value = StoredForecastSnapshot(forecast, sourceForecasts, failedSources)
        }
    }
}

private class TestHistoryPreferences {
    private val values = mutableMapOf<String, Any>()
    var writes = 0
        private set

    val value: android.content.SharedPreferences = proxy(android.content.SharedPreferences::class.java) { _, method, args ->
        when (method.name) {
            "getLong", "getString" -> values[args[0] as String] ?: args[1]
            "edit" -> {
                val pending = mutableMapOf<String, Any>()
                proxy(android.content.SharedPreferences.Editor::class.java) { editor, call, fields ->
                    when (call.name) {
                        "putLong", "putString" -> {
                            pending[fields[0] as String] = requireNotNull(fields[1])
                            editor
                        }
                        "apply" -> {
                            values.putAll(pending)
                            writes++
                            null
                        }
                        else -> error("Unexpected preferences editor call: ${call.name}")
                    }
                }
            }
            else -> error("Unexpected preferences call: ${method.name}")
        }
    }

    private fun <T> proxy(
        type: Class<T>,
        handler: java.lang.reflect.InvocationHandler,
    ): T = type.cast(java.lang.reflect.Proxy.newProxyInstance(type.classLoader, arrayOf(type), handler))
}
