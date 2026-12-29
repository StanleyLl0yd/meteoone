package com.sl.meteoone.forecast.repository

import com.sl.meteoone.core.database.ForecastVerificationArchiveResult
import com.sl.meteoone.core.database.ForecastVerificationHistoryStore
import com.sl.meteoone.core.database.StoredVerificationForecastPoint
import com.sl.meteoone.core.database.StoredVerificationForecastRun
import com.sl.meteoone.core.database.StoredVerificationObservationSeries
import com.sl.meteoone.core.database.VerificationObservationArchiveResult
import com.sl.meteoone.core.database.VerificationObservationStore
import com.sl.meteoone.core.database.VerificationSampleProducer
import com.sl.meteoone.core.model.ForecastCoordinate
import com.sl.meteoone.core.model.ForecastLocation
import com.sl.meteoone.core.model.ForecastOrigin
import com.sl.meteoone.core.model.ForecastProvider
import com.sl.meteoone.core.model.HourlyWeatherPoint
import com.sl.meteoone.core.model.ModelFamily
import com.sl.meteoone.core.model.SourceForecast
import com.sl.meteoone.forecast.data.execution.ExactRunAcquisitionResult
import com.sl.meteoone.forecast.data.execution.ExactRunSourceIdentity
import com.sl.meteoone.forecast.domain.M4DiagnosticStage
import com.sl.meteoone.forecast.domain.M4DiagnosticFailureKind
import com.sl.meteoone.verification.data.ghcnh.GHCNH_SOURCE_ID
import com.sl.meteoone.verification.data.wis2.Wis2SurfaceSeries
import com.sl.meteoone.verification.data.ghcnh.GhcnhObservationSeries
import com.sl.meteoone.verification.data.ghcnh.GhcnhObservationsResult
import com.sl.meteoone.verification.data.ghcnh.GhcnhStationCandidate
import com.sl.meteoone.verification.data.ghcnh.GhcnhStationCandidatesResult
import com.sl.meteoone.verification.data.ghcnh.GhcnhStationMetadata
import com.sl.meteoone.verification.domain.LeadTimeBucket
import com.sl.meteoone.verification.domain.MeteorologicalSeason
import com.sl.meteoone.verification.domain.ObservationStation
import com.sl.meteoone.verification.domain.ScalarVerificationSample
import com.sl.meteoone.verification.domain.SurfaceObservation
import com.sl.meteoone.verification.domain.VerificationContext
import com.sl.meteoone.verification.domain.VerificationParameter
import com.sl.meteoone.verification.domain.VerificationSample
import com.sl.meteoone.verification.domain.VerificationWeightRequest
import java.time.Duration
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.awaitCancellation

class M4VerificationEvidenceCoordinatorTest {
    private val coordinate = ForecastCoordinate(59.9, 30.3)
    private val evaluatedAt = Instant.parse("2026-09-21T12:00:00Z")
    private val station = ObservationStation(
        sourceId = GHCNH_SOURCE_ID,
        stationId = "RSM00026063",
        latitude = 59.9667,
        longitude = 30.3,
        elevationMeters = 4.0,
    )

    @Test
    fun freshWis2IsAcquiredDespiteFreshGhcnhAndUsedOnlyAfterLocalArchive() = runBlocking {
        val wis2Station = station.copy(sourceId = "wmo-wis2-synop:ru-roshydromet", stationId = "0-20000-0-26063")
        val run = storedRun(ModelFamily.NOAA_GFS, evaluatedAt.minus(Duration.ofHours(36)))
        val history = FakeHistoryStore(listOf(run))
        val observations = FakeObservationStore(listOf(
            StoredVerificationObservationSeries(station, listOf(surface(station, evaluatedAt.minusSeconds(60))), emptyList()),
        ))
        val producer = RecordingSampleProducer()
        var attempts = 0
        val coordinator = M4VerificationEvidenceCoordinator(
            historyStore = history,
            observationStore = observations,
            exactRunSource = M4ExactRunSource { _, _, _, _, _, _ -> ExactRunAcquisitionResult(emptyList(), emptyList()) },
            stationCandidateSource = M4StationCandidateSource { _, _, _, _ -> error("GHCNh should be reserve") },
            observationSource = M4ObservationSource { _, _, _ -> error("GHCNh should be reserve") },
            sampleProducer = producer,
            wis2Source = M4FreshObservationSource { _, _, _, end, _ ->
                attempts++
                Wis2SurfaceSeries(wis2Station, listOf(surface(wis2Station, end.minusSeconds(60))))
            },
        )

        coordinator.prepareStoredSamples(coordinate, 12, evaluatedAt)
        assertEquals(0, attempts)
        assertEquals(listOf(station), producer.usedStations)
        producer.usedStations.clear()

        coordinator.catchUp(coordinate, 12, "UTC", evaluatedAt)
        assertEquals(1, attempts)
        assertEquals(1, observations.archiveCalls)
        assertTrue(producer.usedStations.isEmpty())
        coordinator.prepareStoredSamples(coordinate, 12, evaluatedAt.plusSeconds(60))
        assertEquals(listOf(wis2Station), producer.usedStations)
        coordinator.catchUp(coordinate, 12, "UTC", evaluatedAt.plusSeconds(60))
        assertEquals(1, attempts)
    }

    @Test
    fun unavailableWis2KeepsGhcnhEvidenceAndDoesNotCombineSources() = runBlocking {
        val run = storedRun(ModelFamily.NOAA_GFS, evaluatedAt.minus(Duration.ofHours(36)))
        val wis2Station = station.copy(sourceId = "wmo-wis2-synop:ru-roshydromet", stationId = "0-20000-0-26063")
        val observations = FakeObservationStore(listOf(
            StoredVerificationObservationSeries(station, listOf(surface(station, evaluatedAt.minusSeconds(60))), emptyList()),
            StoredVerificationObservationSeries(wis2Station, listOf(surface(wis2Station, evaluatedAt.minus(Duration.ofDays(2)))), emptyList()),
        ))
        val producer = RecordingSampleProducer()
        val coordinator = M4VerificationEvidenceCoordinator(
            historyStore = FakeHistoryStore(listOf(run)),
            observationStore = observations,
            exactRunSource = M4ExactRunSource { _, _, _, _, _, _ -> ExactRunAcquisitionResult(emptyList(), emptyList()) },
            stationCandidateSource = M4StationCandidateSource { _, _, _, _ -> error("Fresh stored reserve sufficient") },
            observationSource = M4ObservationSource { _, _, _ -> error("Fresh stored reserve sufficient") },
            sampleProducer = producer,
            wis2Source = M4FreshObservationSource { _, _, _, _, _ -> null },
        )
        coordinator.prepareSamples(coordinate, 12, "UTC", evaluatedAt)
        assertEquals(listOf(station), producer.usedStations)
        assertEquals(0, observations.archiveCalls)
    }

    @Test
    fun foregroundEvidenceUsesOnlyCommittedLocalPastRunsAndNeverAcquires() = runBlocking {
        val run = storedRun(ModelFamily.NOAA_GFS, evaluatedAt.minus(Duration.ofHours(36)))
        val futureCapture = storedRun(ModelFamily.DWD_ICON, evaluatedAt.minus(Duration.ofHours(36)))
            .copy(firstCapturedAt = evaluatedAt.plusSeconds(1))
        val delivered = run.copy(provider = ForecastProvider.NOAA_NOMADS)
        val offCycle = storedRun(ModelFamily.NOAA_GFS, evaluatedAt.minus(Duration.ofDays(1)))
        val history = FakeHistoryStore(listOf(run, futureCapture, delivered, offCycle))
        val observations = FakeObservationStore(listOf(
            StoredVerificationObservationSeries(
                station, listOf(surface(station, evaluatedAt.minusSeconds(60))), emptyList(),
            ),
        ))
        val producer = RecordingSampleProducer()
        val coordinator = M4VerificationEvidenceCoordinator(
            historyStore = history,
            observationStore = observations,
            exactRunSource = M4ExactRunSource { _, _, _, _, _, _ -> error("Foreground must not acquire runs") },
            stationCandidateSource = M4StationCandidateSource { _, _, _, _ -> error("Foreground must not fetch catalog") },
            observationSource = M4ObservationSource { _, _, _ -> error("Foreground must not fetch observations") },
            sampleProducer = producer,
        )

        M4VerificationMaintenance(coordinator).tryExclusive {
            coordinator.prepareStoredSamples(coordinate, 12, evaluatedAt)
        }

        assertEquals(listOf(run), producer.producedForecasts)
        assertEquals(0, history.archiveCalls)
        assertEquals(0, observations.archiveCalls)
    }

    @Test
    fun slowCatchUpDoesNotBlockForegroundGateOrQueueAnotherCatchUpAndCancellationReleasesGate() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        var reads = 0
        val backing = FakeHistoryStore()
        val history = object : ForecastVerificationHistoryStore by backing {
            override suspend fun readSince(
                coordinate: ForecastCoordinate,
                modelRunFromInclusive: Instant,
            ): List<StoredVerificationForecastRun> {
                reads++
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        val coordinator = M4VerificationEvidenceCoordinator(
            historyStore = history,
            observationStore = FakeObservationStore(),
            exactRunSource = M4ExactRunSource { _, _, _, _, _, _ -> error("Cancelled work must not acquire") },
            stationCandidateSource = M4StationCandidateSource { _, _, _, _ -> error("Unexpected catalog") },
            observationSource = M4ObservationSource { _, _, _ -> error("Unexpected observations") },
        )
        val maintenance = M4VerificationMaintenance(coordinator)
        val worker = async { maintenance.catchUp(coordinate, null, "UTC", evaluatedAt) }
        try {
            withTimeout(5_000) {
                entered.await()
                assertEquals(null, maintenance.tryExclusive<Unit> {
                    error("Busy historical gate must not read local evidence")
                })
                assertFalse(maintenance.catchUp(coordinate, null, "UTC", evaluatedAt))
                assertEquals(1, reads)
            }
        } finally {
            worker.cancelAndJoin()
        }
        withTimeout(5_000) {
            maintenance.exclusive {
                assertEquals(0, backing.archiveCalls)
            }
        }
    }

    @Test
    fun catchUpArchivesHistoryWithoutComputingUnusedSamplesAndNextRefreshUsesIt() = runBlocking {
        val history = FakeHistoryStore()
        val observations = FakeObservationStore(listOf(
            StoredVerificationObservationSeries(
                station, listOf(surface(station, evaluatedAt.minusSeconds(60))), emptyList(),
            ),
        ))
        val producer = RecordingSampleProducer()
        var diagnosticInserts = 0
        val coordinator = M4VerificationEvidenceCoordinator(
            historyStore = history,
            observationStore = observations,
            exactRunSource = M4ExactRunSource { _, _, _, runs, capturedAt, _ ->
                ExactRunAcquisitionResult(
                    forecasts = runs.flatMap { run ->
                        M4_MODEL_TEST_FAMILIES.map { family -> sourceForecast(family, run, capturedAt) }
                    },
                    failedSources = emptyList(),
                )
            },
            stationCandidateSource = M4StationCandidateSource { _, _, _, _ -> error("Stored station sufficient") },
            observationSource = M4ObservationSource { _, _, _ -> error("Stored observations fresh") },
            sampleProducer = producer,
            diagnosticInserted = { diagnosticInserts += it },
        )
        val maintenance = M4VerificationMaintenance(coordinator)
        val attempt = AutomaticHistoryAttempt(evaluatedAt)
        assertTrue(maintenance.catchUp(
            coordinate, 12, "UTC", evaluatedAt, attempt::recordInserted, attempt::recordCount,
        ))
        assertEquals(0, attempt.before)
        assertEquals(6, attempt.after)
        assertEquals(6, attempt.inserted)
        assertEquals(0, diagnosticInserts)
        assertEquals(1, history.archiveCalls)
        assertEquals(emptyList(), producer.producedForecasts)
        assertEquals(6, history.readSince(coordinate, evaluatedAt.minus(Duration.ofDays(30))).size)
        maintenance.tryExclusive {
            coordinator.prepareStoredSamples(coordinate, 12, evaluatedAt.plusSeconds(60))
        }
        assertEquals(6, producer.producedForecasts.size)
    }

    @Test
    fun metadataAllowsEarlyDailyCaptureWithoutDuplicateOrFutureWeightEvidence() = runBlocking {
        val run = Instant.parse("2026-09-21T00:00:00Z")
        val at = run.plus(Duration.ofHours(5))
        val history = FakeHistoryStore()
        val observations = FakeObservationStore(listOf(
            StoredVerificationObservationSeries(
                station, listOf(surface(station, at.minusSeconds(60))), emptyList(),
            ),
        ))
        val producer = RecordingSampleProducer()
        val requested = mutableListOf<ExactRunSourceIdentity>()
        val daily = mutableListOf<Instant>()
        var metadataCalls = 0
        val recorder = RefreshDiagnosticRecorder()
        val coordinator = M4VerificationEvidenceCoordinator(
            historyStore = history,
            observationStore = observations,
            exactRunSource = M4ExactRunSource { _, _, _, runs, _, _ ->
                daily += runs
                ExactRunAcquisitionResult(emptyList(), emptyList())
            },
            stationCandidateSource = M4StationCandidateSource { _, _, _, _ -> error("Stored station sufficient") },
            observationSource = M4ObservationSource { _, _, _ -> error("Stored observations fresh") },
            sampleProducer = producer,
            diagnostics = recorder,
            publicationHintSource = M4PublicationHintSource {
                metadataCalls++
                mapOf(ModelFamily.DWD_ICON to run)
            },
            individualRunSource = M4IndividualRunSource { _, _, _, identities, capturedAt ->
                requested += identities
                ExactRunAcquisitionResult(
                    identities.map { sourceForecast(it.modelFamily, it.modelRun, capturedAt.plusSeconds(1)) },
                    emptyList(),
                )
            },
        )
        recorder.start()
        coordinator.prepareSamples(coordinate, 12, "Europe/Moscow", at)
        val report = recorder.finish(ForecastRefreshResult.Updated, at.plusSeconds(2))
        val identity = ExactRunSourceIdentity(ForecastProvider.OPEN_METEO, ModelFamily.DWD_ICON, run)
        assertEquals(listOf(identity), requested)
        assertTrue(run !in daily)
        assertEquals(1, report.m4PublicationHints)
        assertEquals(ForecastM4IndividualRunResults(1, 0, 1), report.m4IndividualRunResults)
        assertEquals(emptyList(), producer.producedForecasts)
        coordinator.prepareStoredSamples(coordinate, 12, at.plusSeconds(2))
        assertEquals(listOf(run), producer.producedForecasts.map { it.modelRun })

        coordinator.catchUp(coordinate, 12, "Europe/Moscow", at.plusSeconds(60))
        assertEquals(1, metadataCalls)
        assertEquals(1, requested.count { it == identity })
    }

    @Test
    fun observedFamiliesScheduleDifferentCyclesWithinSharedBudgetAndKeepWeightEvidenceSeparate() = runBlocking {
        val gfsRun = evaluatedAt.minus(Duration.ofHours(6))
        val ifsRun = evaluatedAt.minus(Duration.ofHours(18))
        val iconRun = evaluatedAt.minus(Duration.ofHours(24))
        val direct = listOf(
            storedRun(ModelFamily.NOAA_GFS, gfsRun).copy(provider = ForecastProvider.NOAA_NOMADS),
            storedRun(ModelFamily.ECMWF_IFS, ifsRun).copy(provider = ForecastProvider.ECMWF_OPEN_DATA),
            storedRun(ModelFamily.DWD_ICON, iconRun).copy(provider = ForecastProvider.DWD_OPEN_DATA),
        ).map { it.copy(firstCapturedAt = evaluatedAt.minusSeconds(1)) }
        val history = FakeHistoryStore(direct)
        val observations = FakeObservationStore(listOf(
            StoredVerificationObservationSeries(
                station, listOf(surface(station, evaluatedAt.minusSeconds(60))), emptyList(),
            ),
        ))
        val producer = RecordingSampleProducer()
        val recorder = RefreshDiagnosticRecorder()
        val dailyRequests = mutableListOf<List<Instant>>()
        val individualRequests = mutableListOf<List<ExactRunSourceIdentity>>()
        val coordinator = M4VerificationEvidenceCoordinator(
            historyStore = history,
            observationStore = observations,
            exactRunSource = M4ExactRunSource { _, _, _, runs, capturedAt, _ ->
                dailyRequests += runs
                ExactRunAcquisitionResult(
                    runs.flatMap { run -> M4_MODEL_TEST_FAMILIES.map { sourceForecast(it, run, capturedAt) } },
                    emptyList(),
                )
            },
            stationCandidateSource = M4StationCandidateSource { _, _, _, _ -> error("Stored station sufficient") },
            observationSource = M4ObservationSource { _, _, _ -> error("Stored observations fresh") },
            sampleProducer = producer,
            diagnostics = recorder,
            individualRunSource = M4IndividualRunSource { _, _, _, identities, capturedAt ->
                individualRequests += identities
                val successful = identities.filter { it.modelFamily == ModelFamily.NOAA_GFS }
                ExactRunAcquisitionResult(
                    successful.map { sourceForecast(it.modelFamily, it.modelRun, capturedAt) },
                    identities - successful.toSet(),
                )
            },
        )

        recorder.start()
        coordinator.prepareSamples(coordinate, 12, "Europe/Moscow", evaluatedAt)
        val report = recorder.finish(ForecastRefreshResult.Updated, evaluatedAt)
        assertEquals(
            mapOf(ModelFamily.NOAA_GFS to gfsRun, ModelFamily.ECMWF_IFS to ifsRun, ModelFamily.DWD_ICON to iconRun),
            individualRequests.single().associate { it.modelFamily to it.modelRun },
        )
        assertEquals(1, dailyRequests.single().size)
        assertEquals(ForecastM4IndividualRunResults(1, 2, 1), report.m4IndividualRunResults)
        assertTrue(report.exactRunAcquisitionAttempted)
        assertEquals(3, producer.producedForecasts.size)
        assertTrue(producer.producedForecasts.all { it.provider == ForecastProvider.OPEN_METEO &&
            it.modelRun.epochSecond % 86400L == 0L })
        assertEquals(7, history.readSince(coordinate, evaluatedAt.minus(Duration.ofDays(30))).size)

        coordinator.catchUp(coordinate, 12, "Europe/Moscow", evaluatedAt.plusSeconds(60))
        assertTrue(individualRequests[1].none { it in individualRequests[0] })
        assertTrue(dailyRequests.all { it.size <= 1 })
    }

    @Test
    fun bootstrapAcquiresAtMostTwoMissingRunsAndReusesStoredStation() = runBlocking {
        val history = FakeHistoryStore()
        val observations = FakeObservationStore(
            initial = listOf(
                StoredVerificationObservationSeries(
                    station = station,
                    surfaceObservations = listOf(
                        surface(station, evaluatedAt.minus(Duration.ofHours(1))),
                    ),
                    precipitationObservations = emptyList(),
                ),
            ),
        )
        val producer = RecordingSampleProducer()
        var requestedRuns = emptyList<Instant>()
        val coordinator = M4VerificationEvidenceCoordinator(
            historyStore = history,
            observationStore = observations,
            exactRunSource = M4ExactRunSource { _, _, _, runs, capturedAt, _ ->
                requestedRuns = runs
                ExactRunAcquisitionResult(
                    forecasts = runs.flatMap { run ->
                        M4_MODEL_TEST_FAMILIES.map { family ->
                            sourceForecast(family, run, capturedAt)
                        }
                    },
                    failedSources = emptyList(),
                )
            },
            stationCandidateSource = M4StationCandidateSource { _, _, _, _ ->
                error("stored usable station must avoid station-catalog network work")
            },
            observationSource = M4ObservationSource { _, _, _ ->
                error("stored fresh station must avoid observation network work")
            },
            sampleProducer = producer,
        )

        coordinator.prepareSamples(
            coordinate = coordinate,
            elevationMeters = 12,
            timeZoneId = "Europe/Moscow",
            evaluatedAt = evaluatedAt,
        )

        assertEquals(
            listOf(
                Instant.parse("2026-09-20T00:00:00Z"),
                Instant.parse("2026-09-21T00:00:00Z"),
            ),
            requestedRuns,
        )
        assertEquals(1, history.archiveCalls)
        assertEquals(6, producer.producedForecasts.size)
        assertEquals(0, observations.archiveCalls)
    }

    @Test
    fun repeatedIncompleteDatesAdvanceThenBecomeRetryableAfterCooldown() = runBlocking {
        val history = FakeHistoryStore()
        val requests = mutableListOf<List<Instant>>()
        val coordinator = M4VerificationEvidenceCoordinator(
            historyStore = history,
            observationStore = FakeObservationStore(),
            exactRunSource = M4ExactRunSource { _, _, _, runs, capturedAt, _ ->
                requests += runs
                ExactRunAcquisitionResult(
                    runs.map { sourceForecast(ModelFamily.NOAA_GFS, it, capturedAt) },
                    runs.flatMap { run -> listOf(ModelFamily.DWD_ICON, ModelFamily.ECMWF_IFS).map {
                        ExactRunSourceIdentity(ForecastProvider.OPEN_METEO, it, run)
                    } },
                )
            },
            stationCandidateSource = M4StationCandidateSource { _, _, _, _ -> GhcnhStationCandidatesResult.Unavailable },
            observationSource = M4ObservationSource { _, _, _ -> error("No candidates") },
        )
        coordinator.prepareSamples(coordinate, 12, "UTC", evaluatedAt)
        coordinator.prepareSamples(coordinate, 12, "UTC", evaluatedAt.plusSeconds(60))
        assertEquals(2, requests.size)
        assertEquals(4, requests.flatten().distinct().size)
        assertEquals(4, history.readSince(coordinate, evaluatedAt.minus(Duration.ofDays(30))).size)
        coordinator.prepareSamples(coordinate, 12, "UTC", evaluatedAt.plusSeconds(3600))
        assertTrue(requests.first().last() in requests.last())
        assertTrue(requests.last().any { it !in requests.take(2).flatten() })
    }

    @Test
    fun olderRealObservationsGuideAcquisitionEvenAfterRecentHistoryTargetIsReached() = runBlocking {
        val newest = Instant.parse("2026-09-21T00:00:00Z")
        val complete = (0L until 14L).flatMap { offset ->
            M4_MODEL_TEST_FAMILIES.map { storedRun(it, newest.minus(Duration.ofDays(offset))) }
        }
        val observed = newest.minus(Duration.ofDays(18)).plus(Duration.ofHours(12))
        val history = FakeHistoryStore(complete)
        var requested = emptyList<Instant>()
        val coordinator = M4VerificationEvidenceCoordinator(
            historyStore = history,
            observationStore = FakeObservationStore(listOf(
                StoredVerificationObservationSeries(station, listOf(surface(station, observed)), emptyList()),
            )),
            exactRunSource = M4ExactRunSource { _, _, _, runs, capturedAt, _ ->
                requested = runs
                ExactRunAcquisitionResult(runs.flatMap { run ->
                    M4_MODEL_TEST_FAMILIES.map { sourceForecast(it, run, capturedAt) }
                }, emptyList())
            },
            stationCandidateSource = M4StationCandidateSource { _, _, _, _ -> GhcnhStationCandidatesResult.Unavailable },
            observationSource = M4ObservationSource { _, _, _ -> error("No candidates") },
        )
        coordinator.prepareSamples(coordinate, 12, "UTC", evaluatedAt)
        assertEquals(2, requested.size)
        assertTrue(requested.all { !observed.isBefore(it) && !observed.isAfter(it.plus(Duration.ofHours(72))) })
        assertTrue(requested.none { run -> complete.any { it.modelRun == run } })
    }

    @Test
    fun partialDateRetryKeepsFirstCaptureAndArchivesMissingModels() = runBlocking {
        val run = Instant.parse("2026-09-21T00:00:00Z")
        val existing = storedRun(ModelFamily.NOAA_GFS, run)
        val backingHistory = FakeHistoryStore(initial = listOf(existing))
        val history = object : ForecastVerificationHistoryStore by backingHistory {
            override suspend fun archive(
                coordinate: ForecastCoordinate,
                forecasts: List<SourceForecast>,
            ): ForecastVerificationArchiveResult {
                check(forecasts.none {
                    it.origin.modelFamily == existing.modelFamily && it.origin.modelRun == run
                }) { "Immutable archive conflict" }
                return backingHistory.archive(coordinate, forecasts)
            }
        }
        val observations = FakeObservationStore(initial = listOf(
            StoredVerificationObservationSeries(
                station, listOf(surface(station, evaluatedAt.minusSeconds(3600))), emptyList(),
            ),
        ))
        val recorder = RefreshDiagnosticRecorder()
        val producer = RecordingSampleProducer()
        val coordinator = M4VerificationEvidenceCoordinator(
            historyStore = history,
            observationStore = observations,
            exactRunSource = M4ExactRunSource { _, _, _, runs, capturedAt, _ ->
                ExactRunAcquisitionResult(
                    forecasts = runs.flatMap { requested ->
                        M4_MODEL_TEST_FAMILIES.map { family ->
                            sourceForecast(family, requested, capturedAt)
                        }
                    }.map { forecast ->
                        if (forecast.origin.modelFamily == existing.modelFamily && forecast.origin.modelRun == run) {
                            forecast.copy(hourly = forecast.hourly.map { it.copy(temperatureC = 99.0) })
                        } else forecast
                    },
                    failedSources = emptyList(),
                )
            },
            stationCandidateSource = M4StationCandidateSource { _, _, _, _ -> error("Unexpected catalog request") },
            observationSource = M4ObservationSource { _, _, _ -> error("Unexpected observation request") },
            sampleProducer = producer,
            diagnostics = recorder,
        )
        recorder.start()
        coordinator.prepareSamples(coordinate, 12, "UTC", evaluatedAt)
        val report = recorder.finish(ForecastRefreshResult.Updated, evaluatedAt)
        assertEquals(ForecastM4RunResults(6, 0, 1), report.m4RunResults)
        assertEquals(6, report.storedRuns)
        assertEquals(existing, producer.producedForecasts.single {
            it.modelRun == run && it.modelFamily == existing.modelFamily
        })
        assertEquals(6, producer.producedForecasts.size)
    }

    @Test
    fun completeExactCapturesAreNotDownloadedAgainWhenSiblingFamilyIsMissing() = runBlocking {
        val run = Instant.parse("2026-09-21T00:00:00Z")
        fun complete(family: ModelFamily, firstHour: Long): StoredVerificationForecastRun {
            val seed = storedRun(family, run)
            return seed.copy(timeZoneId = "UTC", hourly = (firstHour until firstHour + 72).map { hour ->
                seed.hourly.single().copy(validTime = run.plus(Duration.ofHours(hour)),
                    leadTime = Duration.ofHours(hour))
            })
        }
        val ifs = complete(ModelFamily.ECMWF_IFS, 0)
        val gfs = complete(ModelFamily.NOAA_GFS, 1)
        val partial = storedRun(ModelFamily.DWD_ICON, run.minus(Duration.ofDays(1)))
        val history = FakeHistoryStore(listOf(ifs, gfs, partial))
        val observationStore = FakeObservationStore(listOf(
            StoredVerificationObservationSeries(
                station, listOf(surface(station, evaluatedAt.minusSeconds(3600))), emptyList(),
            ),
        ))
        val recorder = RefreshDiagnosticRecorder()
        var requested = emptySet<ExactRunSourceIdentity>()
        val coordinator = M4VerificationEvidenceCoordinator(
            historyStore = history,
            observationStore = observationStore,
            exactRunSource = M4ExactRunSource { _, _, _, runs, capturedAt, skip ->
                requested = skip
                val forecasts = runs.flatMap { date ->
                    M4_MODEL_TEST_FAMILIES.filter { family ->
                        ExactRunSourceIdentity(ForecastProvider.OPEN_METEO, family, date) !in skip
                    }.map { family -> sourceForecast(family, date, capturedAt) }
                }
                ExactRunAcquisitionResult(forecasts, emptyList())
            },
            stationCandidateSource = M4StationCandidateSource { _, _, _, _ -> error("Unexpected catalog request") },
            observationSource = M4ObservationSource { _, _, _ -> error("Unexpected observation request") },
            diagnostics = recorder,
        )
        recorder.start()
        coordinator.prepareSamples(coordinate, 12, "UTC", evaluatedAt)
        val report = recorder.finish(ForecastRefreshResult.Updated, evaluatedAt)
        assertEquals(setOf(
            ExactRunSourceIdentity(ForecastProvider.OPEN_METEO, ModelFamily.ECMWF_IFS, run),
            ExactRunSourceIdentity(ForecastProvider.OPEN_METEO, ModelFamily.NOAA_GFS, run),
        ), requested)
        assertEquals(ForecastM4RunResults(4, 0, 1, 2), report.m4RunResults)
        val stored = history.readSince(coordinate, evaluatedAt.minus(Duration.ofDays(30)))
        assertEquals(ifs, stored.single { it.modelRun == run && it.modelFamily == ModelFamily.ECMWF_IFS })
        assertEquals(gfs, stored.single { it.modelRun == run && it.modelFamily == ModelFamily.NOAA_GFS })
        assertEquals(partial, stored.single { it.modelRun == partial.modelRun && it.modelFamily == partial.modelFamily })
    }

    @Test
    fun archiveFailurePreservesKnownHistoryCountAndReportsOnlyStageAndKind() = runBlocking {
        val run = Instant.parse("2026-09-21T00:00:00Z")
        val backingHistory = FakeHistoryStore(initial = listOf(storedRun(ModelFamily.NOAA_GFS, run)))
        val history = object : ForecastVerificationHistoryStore by backingHistory {
            override suspend fun archive(
                coordinate: ForecastCoordinate,
                forecasts: List<SourceForecast>,
            ): ForecastVerificationArchiveResult = error("private path and station data")
        }
        val recorder = RefreshDiagnosticRecorder()
        val coordinator = M4VerificationEvidenceCoordinator(
            historyStore = history,
            observationStore = FakeObservationStore(),
            exactRunSource = M4ExactRunSource { _, _, _, _, capturedAt, _ ->
                ExactRunAcquisitionResult(listOf(sourceForecast(ModelFamily.DWD_ICON, run, capturedAt)), emptyList())
            },
            stationCandidateSource = M4StationCandidateSource { _, _, _, _ -> error("Unexpected catalog request") },
            observationSource = M4ObservationSource { _, _, _ -> error("Unexpected observation request") },
            diagnostics = recorder,
        )
        val source = M4ForecastRefreshSource(
            coordinator = coordinator,
            sampleSource = RefreshScopedVerificationWeightSampleSource(),
            delegate = ForecastRefreshSource { _, _, _, _ -> ForecastRefreshSourceResult.Unavailable },
            diagnostics = recorder,
        )
        recorder.start()
        source.forecast(coordinate, 12, "UTC", evaluatedAt)
        val report = recorder.finish(ForecastRefreshResult.Unavailable, evaluatedAt)
        assertTrue(report.m4Failed)
        assertEquals(1, report.storedRuns)
        assertEquals(ForecastM4RunResults(1, 0, 0), report.m4RunResults)
        assertEquals(M4DiagnosticStage.HISTORY_ARCHIVE, report.m4FailureStage)
        assertEquals(M4DiagnosticFailureKind.INVALID_STATE, report.m4FailureKind)
        assertTrue(!report.sanitizedText("0.4.5", "arm64-v8a").contains("private path"))
    }

    @Test
    fun missingStoredObservationBootstrapsGhcnhAndArchivesSelectedSeries() = runBlocking {
        val completeHistory = (0L until 14L).flatMap { offset ->
            val run = Instant.parse("2026-09-21T00:00:00Z").minus(Duration.ofDays(offset))
            M4_MODEL_TEST_FAMILIES.map { family -> storedRun(family, run) }
        }
        val history = FakeHistoryStore(completeHistory)
        val observations = FakeObservationStore()
        val producer = RecordingSampleProducer()
        val metadata = GhcnhStationMetadata(
            stationId = station.stationId,
            latitude = station.latitude,
            longitude = station.longitude,
            elevationMeters = station.elevationMeters,
            state = null,
            name = station.stationId,
            gsn = false,
            hcnCrn = null,
            wmoId = null,
            icao = null,
        )
        val candidate = GhcnhStationCandidate(
            station = metadata,
            distanceKm = 7.0,
            elevationDeltaMeters = 8.0,
        )
        var candidateCalls = 0
        var observationCalls = 0
        val coordinator = M4VerificationEvidenceCoordinator(
            historyStore = history,
            observationStore = observations,
            exactRunSource = M4ExactRunSource { _, _, _, _, _, _ ->
                error("complete recent history must not reacquire exact runs")
            },
            stationCandidateSource = M4StationCandidateSource { _, _, _, _ ->
                candidateCalls += 1
                GhcnhStationCandidatesResult.Available(listOf(candidate))
            },
            observationSource = M4ObservationSource { candidates, _, _ ->
                observationCalls += 1
                assertEquals(listOf(candidate), candidates)
                GhcnhObservationsResult.Available(
                    GhcnhObservationSeries(
                        stationMetadata = metadata,
                        station = station,
                        surfaceObservations = listOf(
                            surface(station, evaluatedAt.minus(Duration.ofHours(2))),
                        ),
                        precipitationObservations = emptyList(),
                        evidence = emptyList(),
                    ),
                )
            },
            sampleProducer = producer,
        )

        coordinator.prepareSamples(
            coordinate = coordinate,
            elevationMeters = 12,
            timeZoneId = "Europe/Moscow",
            evaluatedAt = evaluatedAt,
        )

        assertEquals(1, candidateCalls)
        assertEquals(1, observationCalls)
        assertEquals(1, observations.archiveCalls)
        assertEquals(42, producer.producedForecasts.size)
        assertEquals(listOf(station), observations.readStations(GHCNH_SOURCE_ID))
    }

    @Test
    fun futureStoredEvidenceDoesNotSuppressBoundedObservationRefresh() = runBlocking {
        val completeHistory = (0L until 14L).flatMap { offset ->
            val run = Instant.parse("2026-09-21T00:00:00Z").minus(Duration.ofDays(offset))
            M4_MODEL_TEST_FAMILIES.map { family -> storedRun(family, run) }
        }
        val history = FakeHistoryStore(completeHistory)
        val observations = FakeObservationStore(
            initial = listOf(
                StoredVerificationObservationSeries(
                    station = station,
                    surfaceObservations = listOf(
                        surface(station, evaluatedAt.plus(Duration.ofHours(1))),
                    ),
                    precipitationObservations = emptyList(),
                ),
            ),
        )
        val metadata = GhcnhStationMetadata(
            stationId = station.stationId,
            latitude = station.latitude,
            longitude = station.longitude,
            elevationMeters = station.elevationMeters,
            state = null,
            name = station.stationId,
            gsn = false,
            hcnCrn = null,
            wmoId = null,
            icao = null,
        )
        val candidate = GhcnhStationCandidate(metadata, 7.0, 8.0)
        var candidateCalls = 0
        val coordinator = M4VerificationEvidenceCoordinator(
            historyStore = history,
            observationStore = observations,
            exactRunSource = M4ExactRunSource { _, _, _, _, _, _ ->
                error("complete recent history must not reacquire exact runs")
            },
            stationCandidateSource = M4StationCandidateSource { _, _, _, _ ->
                candidateCalls += 1
                GhcnhStationCandidatesResult.Available(listOf(candidate))
            },
            observationSource = M4ObservationSource { _, _, _ ->
                GhcnhObservationsResult.Available(
                    GhcnhObservationSeries(
                        stationMetadata = metadata,
                        station = station,
                        surfaceObservations = listOf(
                            surface(station, evaluatedAt.minus(Duration.ofHours(2))),
                        ),
                        precipitationObservations = emptyList(),
                        evidence = emptyList(),
                    ),
                )
            },
            sampleProducer = RecordingSampleProducer(),
        )

        coordinator.prepareSamples(
            coordinate = coordinate,
            elevationMeters = 12,
            timeZoneId = "Europe/Moscow",
            evaluatedAt = evaluatedAt,
        )

        assertEquals(1, candidateCalls)
        assertEquals(1, observations.archiveCalls)
    }


    @Test
    fun skipsNearestStoredStationWithoutMeasurementsAndReusesNextUsableStation() = runBlocking {
        val nextStation = station.copy(
            stationId = "RSM00026064",
            latitude = 59.75,
        )
        val history = (0L until 14L).flatMap { offset ->
            val run = Instant.parse("2026-09-21T00:00:00Z").minus(Duration.ofDays(offset))
            M4_MODEL_TEST_FAMILIES.map { family -> storedRun(family, run) }
        }
        val producer = RecordingSampleProducer()
        val coordinator = M4VerificationEvidenceCoordinator(
            historyStore = FakeHistoryStore(history),
            observationStore = FakeObservationStore(
                initial = listOf(
                    StoredVerificationObservationSeries(
                        station = station,
                        surfaceObservations = emptyList(),
                        precipitationObservations = emptyList(),
                    ),
                    StoredVerificationObservationSeries(
                        station = nextStation,
                        surfaceObservations = listOf(
                            surface(nextStation, evaluatedAt.minus(Duration.ofHours(1))),
                        ),
                        precipitationObservations = emptyList(),
                    ),
                ),
            ),
            exactRunSource = M4ExactRunSource { _, _, _, _, _, _ ->
                error("complete history must not require exact-run acquisition")
            },
            stationCandidateSource = M4StationCandidateSource { _, _, _, _ ->
                error("usable stored station must avoid candidate discovery")
            },
            observationSource = M4ObservationSource { _, _, _ ->
                error("usable stored station must avoid observation download")
            },
            sampleProducer = producer,
        )

        coordinator.prepareSamples(coordinate, 12, "Europe/Moscow", evaluatedAt)

        assertEquals(42, producer.producedForecasts.size)
        assertEquals(42, producer.usedStations.size)
        assertTrue(producer.usedStations.all { it == nextStation })
    }

    @Test
    fun refreshScopedSamplesAreVisibleOnlyDuringDelegateForecast() = runBlocking {
        val sample = sample()
        val sampleSource = RefreshScopedVerificationWeightSampleSource()
        val request = weightRequest()
        var visibleDuringDelegate = emptyList<VerificationSample>()
        val source = M4ForecastRefreshSource(
            coordinator = M4VerificationEvidenceSource { _, _, _, _ -> listOf(sample) },
            sampleSource = sampleSource,
            delegate = ForecastRefreshSource { _, _, _, _ ->
                visibleDuringDelegate = sampleSource.samples(request).toList()
                ForecastRefreshSourceResult.Unavailable
            },
        )

        assertEquals(
            ForecastRefreshSourceResult.Unavailable,
            source.forecast(coordinate, null, "UTC", evaluatedAt),
        )
        assertEquals(listOf(sample), visibleDuringDelegate)
        assertEquals(emptyList(), sampleSource.samples(request).toList())
    }

    @Test
    fun acquisitionOverlapsEvidencePreparationButFusionWaitsForSamples() = runBlocking {
        val sample = sample()
        val sampleSource = RefreshScopedVerificationWeightSampleSource()
        val request = weightRequest()
        val evidenceStarted = CompletableDeferred<Unit>()
        val acquisitionStarted = CompletableDeferred<Unit>()
        val source = M4ForecastRefreshSource(
            coordinator = M4VerificationEvidenceSource { _, _, _, _ ->
                evidenceStarted.complete(Unit)
                acquisitionStarted.await()
                listOf(sample)
            },
            sampleSource = sampleSource,
            delegate = object : ForecastRefreshSource {
                override suspend fun forecast(
                    coordinate: ForecastCoordinate, elevationMeters: Int?,
                    timeZoneId: String, generatedAt: Instant,
                ): ForecastRefreshSourceResult = error("Expected split acquisition")
                override suspend fun prepareForecast(
                    coordinate: ForecastCoordinate, elevationMeters: Int?,
                    timeZoneId: String, generatedAt: Instant,
                ): (suspend () -> ForecastRefreshSourceResult) {
                    acquisitionStarted.complete(Unit)
                    evidenceStarted.await()
                    assertEquals(emptyList(), sampleSource.samples(request).toList())
                    return {
                        assertEquals(listOf(sample), sampleSource.samples(request).toList())
                        ForecastRefreshSourceResult.Unavailable
                    }
                }
            },
        )
        withTimeout(5_000) {
            assertEquals(
                ForecastRefreshSourceResult.Unavailable,
                source.forecast(coordinate, null, "UTC", evaluatedAt),
            )
        }
        assertEquals(emptyList(), sampleSource.samples(request).toList())
    }

    @Test
    fun verificationFailureFallsBackToEmptyEvidenceButCancellationPropagates() = runBlocking {
        val sampleSource = RefreshScopedVerificationWeightSampleSource()
        sampleSource.replace(listOf(sample()))
        val request = weightRequest()
        var delegateEvidence = listOf<VerificationSample>(sample())
        val source = M4ForecastRefreshSource(
            coordinator = M4VerificationEvidenceSource { _, _, _, _ ->
                error("planned verification preparation failure")
            },
            sampleSource = sampleSource,
            delegate = ForecastRefreshSource { _, _, _, _ ->
                delegateEvidence = sampleSource.samples(request).toList()
                ForecastRefreshSourceResult.Unavailable
            },
        )

        source.forecast(coordinate, null, "UTC", evaluatedAt)
        assertEquals(emptyList(), delegateEvidence)
        assertEquals(emptyList(), sampleSource.samples(request).toList())

        val cancelled = M4ForecastRefreshSource(
            coordinator = M4VerificationEvidenceSource { _, _, _, _ ->
                throw CancellationException("planned")
            },
            sampleSource = sampleSource,
            delegate = ForecastRefreshSource { _, _, _, _ ->
                error("delegate must not run after cancellation")
            },
        )
        var cancellationObserved = false
        try {
            cancelled.forecast(coordinate, null, "UTC", evaluatedAt)
        } catch (_: CancellationException) {
            cancellationObserved = true
        }
        assertTrue(cancellationObserved)
    }


    @Test
    fun delegatedFailureClearsRefreshScopedEvidenceBeforeNextForecast() = runBlocking {
        val first = sample()
        val sampleSource = RefreshScopedVerificationWeightSampleSource()
        val request = weightRequest()
        var calls = 0
        val source = M4ForecastRefreshSource(
            coordinator = M4VerificationEvidenceSource { _, _, _, _ -> listOf(first) },
            sampleSource = sampleSource,
            delegate = ForecastRefreshSource { _, _, _, _ ->
                calls += 1
                assertEquals(listOf(first), sampleSource.samples(request).toList())
                throw IllegalStateException("simulated forecast failure")
            },
        )

        var exceptionObserved = false
        try {
            source.forecast(coordinate, null, "UTC", evaluatedAt)
        } catch (_: IllegalStateException) {
            exceptionObserved = true
        }

        assertTrue(exceptionObserved)
        assertEquals(1, calls)
        assertEquals(emptyList(), sampleSource.samples(request).toList())
    }

    @Test
    fun freshWis2RetainsSurfaceAndReportsOfficialRainCoverageOutsideWeights() = runBlocking {
        val wis = station.copy(sourceId = "wmo-wis2-synop:ru-roshydromet", stationId = "0-20000-0-26063")
        val run = storedRun(ModelFamily.NOAA_GFS, evaluatedAt.minus(Duration.ofHours(12)))
        val end = evaluatedAt.minusSeconds(3600)
        val interval = com.sl.meteoone.core.model.ForecastInterval(end.minusSeconds(10800), end)
        val rain = com.sl.meteoone.verification.domain.PrecipitationObservation(station, interval, 0.0)
        val point = run.hourly.single().copy(
            validTime = end, leadTime = Duration.ofHours(11),
            precipitationMm = 1.0, precipitationInterval = interval,
        )
        val stored = FakeObservationStore(listOf(
            StoredVerificationObservationSeries(wis, listOf(surface(wis, end)), emptyList()),
        ))
        val metadata = GhcnhStationMetadata(
            stationId = station.stationId,
            latitude = station.latitude,
            longitude = station.longitude,
            elevationMeters = station.elevationMeters,
            state = null,
            name = station.stationId,
            gsn = false,
            hcnCrn = null,
            wmoId = null,
            icao = null,
        )
        val candidate = GhcnhStationCandidate(
            station = metadata,
            distanceKm = 7.0,
            elevationDeltaMeters = 8.0,
        )
        var requests = 0
        val recorder = RefreshDiagnosticRecorder()
        val hourly = point.copy(precipitationInterval = com.sl.meteoone.core.model.ForecastInterval(end.minusSeconds(3600), end))
        fun coordinator(item: StoredVerificationForecastPoint) = M4VerificationEvidenceCoordinator(
            historyStore = FakeHistoryStore(listOf(
                run.copy(hourly = listOf(hourly)),
                run.copy(provider = ForecastProvider.NOAA_NOMADS, hourly = listOf(item)),
            )),
            diagnostics = recorder,
            observationStore = stored,
            exactRunSource = M4ExactRunSource { _, _, _, _, _, _ -> ExactRunAcquisitionResult(emptyList(), emptyList()) },
            wis2Source = M4FreshObservationSource { _, _, _, _, _ -> null },
            stationCandidateSource = M4StationCandidateSource { _, _, _, _ ->
                GhcnhStationCandidatesResult.Available(listOf(candidate))
            },
            observationSource = M4ObservationSource { _, _, _ ->
                requests++
                GhcnhObservationsResult.Available(GhcnhObservationSeries(
                    stationMetadata = metadata, station = station, surfaceObservations = listOf(surface(station, end)),
                    precipitationObservations = listOf(rain), evidence = emptyList(),
                ))
            },
        )
        coordinator(hourly).catchUp(coordinate, 12, "UTC", evaluatedAt)
        assertEquals(0, requests)
        val source = coordinator(point)
        repeat(2) { source.catchUp(coordinate, 12, "UTC", evaluatedAt) }
        recorder.start()
        val samples = source.prepareSamples(coordinate, 12, "UTC", evaluatedAt)
        val report = recorder.finish(ForecastRefreshResult.Updated, evaluatedAt)
        assertEquals(1, requests)
        assertEquals(1, report.officialRainOverlaps)
        assertEquals(wis, samples.single { it.parameter == VerificationParameter.TEMPERATURE }.station)
        assertTrue(samples.none { it.parameter == VerificationParameter.PRECIPITATION })
        val other = station.copy(stationId = "RSM00026064", latitude = 60.0)
        stored.archive(wis, listOf(surface(wis, evaluatedAt.minus(Duration.ofDays(2)))), emptyList())
        stored.archive(other, listOf(surface(other, end)), emptyList())
        val fallback = source.prepareStoredSamples(coordinate, 12, evaluatedAt)
        assertEquals(other, fallback.single { it.parameter == VerificationParameter.TEMPERATURE }.station)
    }

    private fun sourceForecast(
        family: ModelFamily,
        run: Instant,
        capturedAt: Instant,
    ): SourceForecast = SourceForecast(
        origin = ForecastOrigin(
            provider = ForecastProvider.OPEN_METEO,
            modelFamily = family,
            modelRun = run,
            generatedAt = capturedAt,
        ),
        location = ForecastLocation(
            latitude = coordinate.latitude,
            longitude = coordinate.longitude,
            elevationMeters = 12,
            timeZoneId = "Europe/Moscow",
        ),
        hourly = listOf(
            HourlyWeatherPoint(
                time = run.plus(Duration.ofHours(6)),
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
        ),
    )

    private fun storedRun(
        family: ModelFamily,
        run: Instant,
    ): StoredVerificationForecastRun = StoredVerificationForecastRun(
        coordinate = coordinate,
        provider = ForecastProvider.OPEN_METEO,
        modelFamily = family,
        modelRun = run,
        firstCapturedAt = run.plus(Duration.ofHours(8)),
        elevationMeters = 12,
        timeZoneId = "Europe/Moscow",
        hourly = listOf(
            StoredVerificationForecastPoint(
                validTime = run.plus(Duration.ofHours(6)),
                leadTime = Duration.ofHours(6),
                temperatureC = 10.0,
                pressureSeaLevelHpa = null,
                windSpeedMps = null,
                windDirectionDegrees = null,
                precipitationMm = null,
                precipitationInterval = null,
            ),
        ),
    )

    private fun surface(
        station: ObservationStation,
        observedAt: Instant,
    ): SurfaceObservation = SurfaceObservation(
        station = station,
        observedAt = observedAt,
        temperatureC = 9.0,
        pressureSeaLevelHpa = null,
        windSpeedMps = null,
        windDirectionDegrees = null,
    )

    private fun sample(): VerificationSample {
        val run = evaluatedAt.minus(Duration.ofDays(1))
        val validTime = run.plus(Duration.ofHours(12))
        return ScalarVerificationSample(
            context = VerificationContext(
                coordinate = coordinate,
                provider = ForecastProvider.OPEN_METEO,
                modelFamily = ModelFamily.NOAA_GFS,
                modelRun = run,
                validTime = validTime,
                timeZoneId = "UTC",
            ),
            station = station,
            parameter = VerificationParameter.TEMPERATURE,
            observedAt = validTime,
            predicted = 10.0,
            observed = 9.0,
        )
    }

    private fun weightRequest() = VerificationWeightRequest(
        coordinate = coordinate,
        season = MeteorologicalSeason.AUTUMN,
        parameter = VerificationParameter.TEMPERATURE,
        leadBucket = LeadTimeBucket.H6_24,
        modelFamilies = setOf(ModelFamily.NOAA_GFS, ModelFamily.DWD_ICON),
        evaluatedAt = evaluatedAt,
    )
}

internal class FakeHistoryStore(
    initial: List<StoredVerificationForecastRun> = emptyList(),
) : ForecastVerificationHistoryStore {
    private val runs = initial.toMutableList()
    var archiveCalls: Int = 0
        private set

    override suspend fun archive(
        coordinate: ForecastCoordinate,
        forecasts: List<SourceForecast>,
    ): ForecastVerificationArchiveResult {
        archiveCalls += 1
        forecasts.forEach { forecast ->
            val run = requireNotNull(forecast.origin.modelRun)
            val stored = StoredVerificationForecastRun(
                coordinate = coordinate,
                provider = forecast.origin.provider,
                modelFamily = forecast.origin.modelFamily,
                modelRun = run,
                firstCapturedAt = forecast.origin.generatedAt,
                elevationMeters = forecast.location.elevationMeters,
                timeZoneId = forecast.location.timeZoneId,
                hourly = forecast.hourly.map { point ->
                    StoredVerificationForecastPoint(
                        validTime = point.time,
                        leadTime = Duration.between(run, point.time),
                        temperatureC = point.temperatureC,
                        pressureSeaLevelHpa = point.pressureSeaLevelHpa,
                        windSpeedMps = point.windSpeedMps,
                        windDirectionDegrees = point.windDirectionDegrees,
                        precipitationMm = point.precipitationMm,
                        precipitationInterval = point.precipitationInterval,
                    )
                },
            )
            runs.removeAll {
                it.provider == stored.provider &&
                    it.modelFamily == stored.modelFamily &&
                    it.modelRun == stored.modelRun
            }
            runs += stored
        }
        return ForecastVerificationArchiveResult(
            insertedRuns = forecasts.size,
            insertedPoints = forecasts.sumOf { it.hourly.size },
            existingPoints = 0,
            skippedWithoutModelRun = 0,
            skippedExpiredRuns = 0,
            prunedRuns = 0,
        )
    }

    override suspend fun readSince(
        coordinate: ForecastCoordinate,
        modelRunFromInclusive: Instant,
    ): List<StoredVerificationForecastRun> =
        runs.filter {
            it.coordinate == coordinate && !it.modelRun.isBefore(modelRunFromInclusive)
        }
}

internal class FakeObservationStore(
    initial: List<StoredVerificationObservationSeries> = emptyList(),
) : VerificationObservationStore {
    private val series = initial.associateBy { it.station.sourceId to it.station.stationId }
        .toMutableMap()
    var archiveCalls: Int = 0
        private set

    override suspend fun archive(
        station: ObservationStation,
        surfaceObservations: List<SurfaceObservation>,
        precipitationObservations: List<com.sl.meteoone.verification.domain.PrecipitationObservation>,
    ): VerificationObservationArchiveResult {
        archiveCalls += 1
        series[station.sourceId to station.stationId] = StoredVerificationObservationSeries(
            station = station,
            surfaceObservations = surfaceObservations,
            precipitationObservations = precipitationObservations,
        )
        return VerificationObservationArchiveResult(
            stationInserted = true,
            insertedSurface = surfaceObservations.size,
            enrichedSurface = 0,
            existingSurface = 0,
            skippedExpiredSurface = 0,
            insertedPrecipitation = precipitationObservations.size,
            existingPrecipitation = 0,
            skippedExpiredPrecipitation = 0,
            prunedSurface = 0,
            prunedPrecipitation = 0,
            prunedStations = 0,
        )
    }

    override suspend fun readStations(sourceId: String): List<ObservationStation> =
        series.values
            .map(StoredVerificationObservationSeries::station)
            .filter { it.sourceId == sourceId }
            .sortedBy(ObservationStation::stationId)

    override suspend fun readSince(
        sourceId: String,
        stationId: String,
        fromInclusive: Instant,
    ): StoredVerificationObservationSeries? =
        series[sourceId to stationId]?.let { stored ->
            StoredVerificationObservationSeries(
                station = stored.station,
                surfaceObservations = stored.surfaceObservations.filter {
                    !it.observedAt.isBefore(fromInclusive)
                },
                precipitationObservations = stored.precipitationObservations.filter {
                    !it.interval.end.isBefore(fromInclusive)
                },
            )
        }
}

private class RecordingSampleProducer : VerificationSampleProducer {
    val producedForecasts = mutableListOf<StoredVerificationForecastRun>()
    val usedStations = mutableListOf<ObservationStation>()

    override fun produce(
        forecast: StoredVerificationForecastRun,
        observations: StoredVerificationObservationSeries,
    ): List<VerificationSample> {
        producedForecasts += forecast
        usedStations += observations.station
        return emptyList()
    }
}

private val M4_MODEL_TEST_FAMILIES = listOf(
    ModelFamily.ECMWF_IFS,
    ModelFamily.DWD_ICON,
    ModelFamily.NOAA_GFS,
)
