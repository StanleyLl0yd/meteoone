package com.sl.meteoone.forecast.data.execution

import com.sl.meteoone.core.model.ForecastCoordinate
import com.sl.meteoone.core.model.ForecastLocation
import com.sl.meteoone.core.model.ForecastOrigin
import com.sl.meteoone.core.model.ForecastProvider
import com.sl.meteoone.core.model.HourlyWeatherPoint
import com.sl.meteoone.core.model.ModelFamily
import com.sl.meteoone.core.model.SourceForecast
import com.sl.meteoone.core.model.WeatherCondition
import com.sl.meteoone.core.network.BoundedHttpsFailureReason
import com.sl.meteoone.core.network.BoundedHttpsResult
import com.sl.meteoone.forecast.data.openmeteo.OpenMeteoModel
import com.sl.meteoone.forecast.data.transport.ForecastTransportFailure
import com.sl.meteoone.forecast.domain.ForecastDiagnosticProbe
import com.sl.meteoone.forecast.domain.ForecastOfficialRunPolicy
import com.sl.meteoone.forecast.domain.ForecastSourceIdentity
import com.sl.meteoone.forecast.verification.VerificationWeightSampleSource
import com.sl.meteoone.verification.domain.LeadTimeBucket
import com.sl.meteoone.verification.domain.ObservationStation
import com.sl.meteoone.verification.domain.ScalarVerificationSample
import com.sl.meteoone.verification.domain.VerificationContext
import com.sl.meteoone.verification.domain.VerificationParameter
import com.sl.meteoone.verification.domain.VerificationSample
import com.sl.meteoone.verification.domain.VerificationWeightRequest
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class M1ForecastEngineTest {
    private val location = ForecastLocation(
        latitude = 59.9,
        longitude = 30.3,
        elevationMeters = 20,
        timeZoneId = "Europe/Moscow",
    )
    private val generatedAt = Instant.parse("2026-09-14T12:30:00Z")

    @Test
    fun composesExact72HourBaselineWithBoundedDirectCrossChecks() {
        val executor = FakeForecastSourceExecutor()
        val available = assertIs<M1ForecastEngineResult.Available>(
            M1ForecastEngine(executor).forecast(location, generatedAt),
        )

        assertEquals(72, available.forecast.hourly.size)
        assertEquals(
            Instant.parse("2026-09-14T13:00:00Z"),
            available.forecast.hourly.first().weather.time,
        )
        assertEquals(
            Instant.parse("2026-09-17T12:00:00Z"),
            available.forecast.hourly.last().weather.time,
        )

        val ecmwfCrossCheckTime = Instant.parse("2026-09-14T15:00:00Z")
        val ecmwfCrossCheckPoint = available.forecast.hourly.single {
            it.weather.time == ecmwfCrossCheckTime
        }
        assertEquals(2, ecmwfCrossCheckPoint.providerCount)
        assertEquals(3, ecmwfCrossCheckPoint.independentEvidenceCount)
        assertEquals(6, available.successfulSources.size)
        assertEquals(
            available.successfulSources,
            available.sourceForecasts.map { source ->
                m1Identity(source.origin.provider, source.origin.modelFamily)
            },
        )
        assertEquals(
            listOf(1, 72, 1, 72, 1, 72),
            available.sourceForecasts.map { it.hourly.size },
        )

        assertEquals(Instant.parse("2026-09-14T00:00:00Z"), executor.modelRuns.single())
        assertEquals(listOf(13), executor.noaaHours)
        assertEquals(listOf(15), executor.ecmwfHours)
        assertEquals(listOf(13), executor.dwdHours)
        assertEquals(
            listOf(
                OpenMeteoModel.NOAA_GFS_GLOBAL,
                OpenMeteoModel.ECMWF_IFS,
                OpenMeteoModel.DWD_ICON_GLOBAL,
            ),
            executor.openMeteoModels,
        )
        assertEquals(emptyList(), available.failedSources)
    }

    @Test
    fun parallelAcquisitionOverlapsProviderGroupsAndPreservesCanonicalOrdering() = runBlocking {
        val underlying = FakeForecastSourceExecutor()
        val officialStarted = CountDownLatch(1)
        val ecmwfStarted = CountDownLatch(1)
        val openStarted = CountDownLatch(1)
        val executor = object : ForecastSourceExecutor by underlying {
            override fun noaa(
                modelRun: Instant, forecastHour: Int, coordinate: ForecastCoordinate,
                location: ForecastLocation, generatedAt: Instant,
            ): SourceForecast {
                officialStarted.countDown()
                check(openStarted.await(5, TimeUnit.SECONDS))
                check(ecmwfStarted.await(5, TimeUnit.SECONDS))
                return underlying.noaa(modelRun, forecastHour, coordinate, location, generatedAt)
            }
            override fun ecmwf(
                modelRun: Instant, forecastHour: Int, coordinate: ForecastCoordinate,
                location: ForecastLocation, generatedAt: Instant,
            ): SourceForecast {
                ecmwfStarted.countDown()
                check(officialStarted.await(5, TimeUnit.SECONDS))
                return underlying.ecmwf(modelRun, forecastHour, coordinate, location, generatedAt)
            }
            override fun openMeteo(
                model: OpenMeteoModel, coordinate: ForecastCoordinate,
                location: ForecastLocation, generatedAt: Instant,
            ): SourceForecast {
                openStarted.countDown()
                check(officialStarted.await(5, TimeUnit.SECONDS))
                return underlying.openMeteo(model, coordinate, location, generatedAt)
            }
        }
        val prepared = M1ForecastEngine(executor).prepareForecast(
            ForecastCoordinate(location.latitude, location.longitude),
            location.elevationMeters, location.timeZoneId, generatedAt,
        )
        val actual = assertIs<M1ForecastEngineResult.Available>(prepared())
        val expected = assertIs<M1ForecastEngineResult.Available>(
            M1ForecastEngine(FakeForecastSourceExecutor()).forecast(location, generatedAt),
        )
        assertEquals(expected.successfulSources, actual.successfulSources)
        assertEquals(expected.failedSources, actual.failedSources)
        assertEquals(expected.forecast, actual.forecast)
        assertEquals(expected.sourceForecasts, actual.sourceForecasts)
    }

    @Test
    fun fullHorizonPreviewDoesNotWaitForSlowOfficialGroup() = runBlocking {
        val underlying = FakeForecastSourceExecutor()
        val preview = CountDownLatch(1)
        val executor = object : ForecastSourceExecutor by underlying {
            override fun noaa(
                modelRun: Instant, forecastHour: Int, coordinate: ForecastCoordinate,
                location: ForecastLocation, generatedAt: Instant,
            ): SourceForecast {
                check(preview.await(5, TimeUnit.SECONDS)) { "Preview waited for the official group" }
                return underlying.noaa(modelRun, forecastHour, coordinate, location, generatedAt)
            }
        }
        val revisions = mutableListOf<M1ForecastEngineResult.Available>()
        val prepared = M1ForecastEngine(executor).prepareForecast(
            ForecastCoordinate(location.latitude, location.longitude),
            location.elevationMeters, location.timeZoneId, generatedAt,
            onPartial = { fuse ->
                val result = assertIs<M1ForecastEngineResult.Available>(fuse())
                assertEquals(72, result.forecast.hourly.size)
                revisions += result
                preview.countDown()
            },
        )
        assertTrue(revisions.isNotEmpty())
        assertTrue(revisions.first().successfulSources.all { it.provider == ForecastProvider.OPEN_METEO })
        val final = assertIs<M1ForecastEngineResult.Available>(prepared())
        assertEquals(6, final.successfulSources.size)
        assertEquals(emptyList(), final.failedSources)
    }

    @Test
    fun failedFirstBaselineDoesNotPreventLaterPreview() = runBlocking {
        val missing = ForecastSourceIdentity(ForecastProvider.OPEN_METEO, ModelFamily.NOAA_GFS)
        val executor = FakeForecastSourceExecutor(failures = setOf(missing))
        val previews = mutableListOf<M1ForecastEngineResult.Available>()
        val prepared = M1ForecastEngine(executor).prepareForecast(
            ForecastCoordinate(location.latitude, location.longitude),
            location.elevationMeters, location.timeZoneId, generatedAt,
            onPartial = { fuse -> previews += assertIs<M1ForecastEngineResult.Available>(fuse()) },
        )
        assertTrue(previews.isNotEmpty())
        assertTrue(previews.first().successfulSources.any {
            it.provider == ForecastProvider.OPEN_METEO && it.modelFamily == ModelFamily.ECMWF_IFS
        })
        val final = assertIs<M1ForecastEngineResult.Available>(prepared())
        assertEquals(listOf(m1Identity(missing.provider, missing.modelFamily)), final.failedSources)
        assertEquals(72, final.forecast.hourly.size)
    }

    @Test
    fun lateNormalizedResponseCannotEnterFinalFusion() = runBlocking {
        val underlying = FakeForecastSourceExecutor()
        val executor = object : ForecastSourceExecutor by underlying {
            override fun openMeteo(
                model: OpenMeteoModel, coordinate: ForecastCoordinate,
                location: ForecastLocation, generatedAt: Instant,
            ): SourceForecast {
                if (model == OpenMeteoModel.NOAA_GFS_GLOBAL) {
                    try {
                        Thread.sleep(200)
                    } catch (_: InterruptedException) {
                        // Model an adapter which returns even after interruption.
                    }
                }
                return underlying.openMeteo(model, coordinate, location, generatedAt)
            }
        }
        val prepared = M1ForecastEngine(executor, sourceDeadlineMillis = { provider, family ->
            if (provider == ForecastProvider.OPEN_METEO && family == ModelFamily.NOAA_GFS) 50L else 5_000L
        }).prepareForecast(
            ForecastCoordinate(location.latitude, location.longitude),
            location.elevationMeters, location.timeZoneId, generatedAt,
        )
        val final = assertIs<M1ForecastEngineResult.Available>(prepared())
        assertTrue(m1Identity(ForecastProvider.OPEN_METEO, ModelFamily.NOAA_GFS) in final.failedSources)
        assertEquals(72, final.forecast.hourly.size)
    }

    @Test
    fun cancellingSourceCancelsProgressiveAcquisition(): Unit = runBlocking {
        val underlying = FakeForecastSourceExecutor()
        val executor = object : ForecastSourceExecutor by underlying {
            override fun openMeteo(
                model: OpenMeteoModel, coordinate: ForecastCoordinate,
                location: ForecastLocation, generatedAt: Instant,
            ): SourceForecast = throw kotlinx.coroutines.CancellationException("test cancellation")
        }
        assertFailsWith<kotlinx.coroutines.CancellationException> {
            M1ForecastEngine(executor).prepareForecast(
                ForecastCoordinate(location.latitude, location.longitude),
                location.elevationMeters, location.timeZoneId, generatedAt,
                onPartial = { error("No full-horizon source completed") },
            )
        }
    }

    @Test
    fun dwdMissingCyclesUseAtMostTwoPreviousRunsWithoutChangingValidTime() {
        val executor = FakeForecastSourceExecutor(dwdHttpFailures = listOf(404, 404))
        val available = assertIs<M1ForecastEngineResult.Available>(
            M1ForecastEngine(executor).forecast(location, generatedAt),
        )
        assertEquals(
            listOf(
                Instant.parse("2026-09-14T00:00:00Z"),
                Instant.parse("2026-09-13T18:00:00Z"),
                Instant.parse("2026-09-13T12:00:00Z"),
            ),
            executor.dwdRuns,
        )
        assertEquals(listOf(13, 19, 25), executor.dwdHours)
        assertEquals(listOf(13), executor.noaaHours)
        assertEquals(listOf(15), executor.ecmwfHours)
        val dwd = available.sourceForecasts.single { it.origin.provider == ForecastProvider.DWD_OPEN_DATA }
        assertEquals(executor.dwdRuns.last(), dwd.origin.modelRun)
        assertEquals(Instant.parse("2026-09-14T13:00:00Z"), dwd.hourly.single().time)
        assertEquals(6, available.successfulSources.size)
        assertTrue(available.failedSources.isEmpty())
    }

    @Test
    fun dwdStopsAfterThreeMissingRunsOrTheFirstOtherHttpFailure() {
        listOf(
            listOf(404, 404, 404, 404) to listOf(13, 19, 25),
            listOf(503) to listOf(13),
            listOf(404, 403, 404) to listOf(13, 19),
        ).forEach { (failures, expectedHours) ->
            val executor = FakeForecastSourceExecutor(dwdHttpFailures = failures)
            val available = assertIs<M1ForecastEngineResult.Available>(
                M1ForecastEngine(executor).forecast(location, generatedAt),
            )
            assertEquals(expectedHours, executor.dwdHours)
            assertEquals(listOf(m1Identity(ForecastProvider.DWD_OPEN_DATA, ModelFamily.DWD_ICON)), available.failedSources)
            assertEquals(72, available.forecast.hourly.size)
            assertTrue(available.sourceForecasts.none { it.origin.provider == ForecastProvider.DWD_OPEN_DATA })
        }
    }

    @Test
    fun dwdFallbackRejectsIncorrectRunProvenanceWithoutFurtherRetry() {
        val executor = FakeForecastSourceExecutor(
            dwdHttpFailures = listOf(404),
            dwdReturnedRun = Instant.parse("2026-09-14T00:00:00Z"),
        )
        val available = assertIs<M1ForecastEngineResult.Available>(
            M1ForecastEngine(executor).forecast(location, generatedAt),
        )
        assertEquals(listOf(13, 19), executor.dwdHours)
        assertEquals(listOf(m1Identity(ForecastProvider.DWD_OPEN_DATA, ModelFamily.DWD_ICON)), available.failedSources)
    }

    @Test
    fun verificationWeightedFactoryReachesM1FusionWithoutInferringOpenMeteoRun() {
        val queries = mutableListOf<VerificationWeightRequest>()
        val engine = verificationWeightedM1ForecastEngine(
            sourceExecutor = FakeForecastSourceExecutor(),
            sampleSource = VerificationWeightSampleSource { request ->
                queries += request
                stableWeightSamples(request)
            },
        )

        val available = assertIs<M1ForecastEngineResult.Available>(
            engine.forecast(location, generatedAt),
        )

        val weightedHour = available.forecast.hourly.single {
            it.weather.time == Instant.parse("2026-09-14T13:00:00Z")
        }
        val weightedTemperature = requireNotNull(weightedHour.weather.temperatureC)
        assertTrue(abs(weightedTemperature - (33.2 / 3.0)) < 1e-12)

        val ordinaryHour = available.forecast.hourly.single {
            it.weather.time == Instant.parse("2026-09-14T14:00:00Z")
        }
        assertEquals(11.0, ordinaryHour.weather.temperatureC)

        val request = queries.single()
        assertEquals(VerificationParameter.TEMPERATURE, request.parameter)
        assertEquals(LeadTimeBucket.H6_24, request.leadBucket)
        assertEquals(
            setOf(ModelFamily.NOAA_GFS, ModelFamily.DWD_ICON),
            request.modelFamilies,
        )
        assertEquals(ForecastCoordinate(59.9, 30.3), request.coordinate)
    }

    @Test
    fun preservesPartialFailureWhileKeeping72HourForecast() {
        val executor = FakeForecastSourceExecutor(
            failures = setOf(
                ForecastSourceIdentity(ForecastProvider.ECMWF_OPEN_DATA, ModelFamily.ECMWF_IFS),
                ForecastSourceIdentity(ForecastProvider.OPEN_METEO, ModelFamily.DWD_ICON),
            ),
        )

        val horizonResults = mutableMapOf<ForecastSourceIdentity, Boolean>()
        val diagnostics = object : ForecastDiagnosticProbe {
            override fun sourceHorizonResult(provider: ForecastProvider, family: ModelFamily, usable: Boolean) {
                horizonResults[ForecastSourceIdentity(provider, family)] = usable
            }
        }

        val available = assertIs<M1ForecastEngineResult.Available>(
            M1ForecastEngine(executor, diagnostics = diagnostics).forecast(location, generatedAt),
        )

        assertEquals(72, available.forecast.hourly.size)
        assertEquals(4, available.successfulSources.size)
        assertEquals(6, horizonResults.size)
        assertEquals(4, horizonResults.values.count { it })
        assertEquals(false, horizonResults[ForecastSourceIdentity(ForecastProvider.ECMWF_OPEN_DATA, ModelFamily.ECMWF_IFS)])
        assertEquals(
            available.successfulSources,
            available.sourceForecasts.map { source ->
                m1Identity(source.origin.provider, source.origin.modelFamily)
            },
        )
        assertEquals(2, available.failedSources.size)
        assertTrue(
            m1Identity(ForecastProvider.ECMWF_OPEN_DATA, ModelFamily.ECMWF_IFS) in
                available.failedSources,
        )
        assertTrue(
            m1Identity(ForecastProvider.OPEN_METEO, ModelFamily.DWD_ICON) in
                available.failedSources,
        )
    }

    @Test
    fun reportsUnavailableWhenEvery72HourBaselineFailsEvenIfDirectCrossChecksSucceeded() {
        val executor = FakeForecastSourceExecutor(
            failures = setOf(
                ForecastSourceIdentity(ForecastProvider.OPEN_METEO, ModelFamily.NOAA_GFS),
                ForecastSourceIdentity(ForecastProvider.OPEN_METEO, ModelFamily.ECMWF_IFS),
                ForecastSourceIdentity(ForecastProvider.OPEN_METEO, ModelFamily.DWD_ICON),
            ),
        )

        val horizonResults = mutableMapOf<ForecastSourceIdentity, Boolean>()
        val diagnostics = object : ForecastDiagnosticProbe {
            override fun sourceHorizonResult(provider: ForecastProvider, family: ModelFamily, usable: Boolean) {
                horizonResults[ForecastSourceIdentity(provider, family)] = usable
            }
        }

        val unavailable = assertIs<M1ForecastEngineResult.Unavailable>(
            M1ForecastEngine(executor, diagnostics = diagnostics).forecast(location, generatedAt),
        )

        assertEquals(
            setOf(
                m1Identity(ForecastProvider.NOAA_NOMADS, ModelFamily.NOAA_GFS),
                m1Identity(ForecastProvider.ECMWF_OPEN_DATA, ModelFamily.ECMWF_IFS),
                m1Identity(ForecastProvider.DWD_OPEN_DATA, ModelFamily.DWD_ICON),
            ),
            unavailable.successfulCrossChecks.toSet(),
        )
        assertEquals(3, unavailable.failedSources.size)
        assertTrue(horizonResults.isEmpty())
    }

    @Test
    fun reportsUnavailableWhenEverySourceFails() {
        val executor = FakeForecastSourceExecutor(
            failures = setOf(
                ForecastSourceIdentity(ForecastProvider.NOAA_NOMADS, ModelFamily.NOAA_GFS),
                ForecastSourceIdentity(ForecastProvider.OPEN_METEO, ModelFamily.NOAA_GFS),
                ForecastSourceIdentity(ForecastProvider.ECMWF_OPEN_DATA, ModelFamily.ECMWF_IFS),
                ForecastSourceIdentity(ForecastProvider.OPEN_METEO, ModelFamily.ECMWF_IFS),
                ForecastSourceIdentity(ForecastProvider.DWD_OPEN_DATA, ModelFamily.DWD_ICON),
                ForecastSourceIdentity(ForecastProvider.OPEN_METEO, ModelFamily.DWD_ICON),
            ),
        )

        val unavailable = assertIs<M1ForecastEngineResult.Unavailable>(
            M1ForecastEngine(executor).forecast(location, generatedAt),
        )

        assertEquals(emptyList(), unavailable.successfulCrossChecks)
        assertEquals(6, unavailable.failedSources.size)
    }

    @Test
    fun rejectsLocationThatDidNotPassForecastCoordinatePrivacyNormalization() {
        val rawLocation = location.copy(latitude = 59.9343, longitude = 30.3351)

        assertFailsWith<IllegalArgumentException> {
            M1ForecastEngine(FakeForecastSourceExecutor()).forecast(rawLocation, generatedAt)
        }
    }

    @Test
    fun selectsConservativeOperationalRunAndAlignsEcmwfToThreeHours() {
        val beforeNextEligibleCycle = Instant.parse("2026-09-14T12:59:59Z")
        val afterNextEligibleCycle = Instant.parse("2026-09-14T13:00:01Z")

        assertEquals(
            Instant.parse("2026-09-14T00:00:00Z"),
            ForecastOfficialRunPolicy.selectModelRun(beforeNextEligibleCycle),
        )
        assertEquals(
            Instant.parse("2026-09-14T06:00:00Z"),
            ForecastOfficialRunPolicy.selectModelRun(afterNextEligibleCycle),
        )
        assertEquals(
            13,
            ForecastOfficialRunPolicy.hourlyForecastHour(
                Instant.parse("2026-09-14T00:00:00Z"),
                generatedAt,
            ),
        )
        assertEquals(
            15,
            ForecastOfficialRunPolicy.ecmwfForecastHour(
                Instant.parse("2026-09-14T00:00:00Z"),
                generatedAt,
            ),
        )
    }

    private fun stableWeightSamples(
        request: VerificationWeightRequest,
    ): List<VerificationSample> {
        val station = ObservationStation(
            sourceId = "NOAA_GHCNH",
            stationId = "TEST0000001",
            latitude = 59.8,
            longitude = 30.2,
            elevationMeters = 12.0,
        )
        val firstRun = Instant.parse("2026-09-01T00:00:00Z")
        return request.modelFamilies.flatMap { family ->
            buildList {
                repeat(14) { runIndex ->
                    val modelRun = firstRun.plus(Duration.ofDays(runIndex.toLong()))
                    val points = if (runIndex == 13) 6 else 10
                    repeat(points) { pointIndex ->
                        val validTime = modelRun.plus(Duration.ofHours(7L + pointIndex))
                        add(
                            ScalarVerificationSample(
                                context = VerificationContext(
                                    coordinate = request.coordinate,
                                    provider = when (family) {
                                        ModelFamily.NOAA_GFS -> ForecastProvider.NOAA_NOMADS
                                        ModelFamily.DWD_ICON -> ForecastProvider.DWD_OPEN_DATA
                                        ModelFamily.ECMWF_IFS -> ForecastProvider.ECMWF_OPEN_DATA
                                        ModelFamily.UNKNOWN -> error("Unknown model family is not M4 evidence")
                                    },
                                    modelFamily = family,
                                    modelRun = modelRun,
                                    validTime = validTime,
                                    timeZoneId = location.timeZoneId,
                                ),
                                station = station,
                                parameter = request.parameter,
                                observedAt = validTime,
                                predicted = when (family) {
                                    ModelFamily.NOAA_GFS -> 1.0
                                    ModelFamily.DWD_ICON -> 2.0
                                    ModelFamily.ECMWF_IFS -> 3.0
                                    ModelFamily.UNKNOWN -> error("Unknown model family is not M4 evidence")
                                },
                                observed = 0.0,
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun m1Identity(
        provider: ForecastProvider,
        modelFamily: ModelFamily,
    ) = M1ForecastSourceIdentity(provider, modelFamily)

    private inner class FakeForecastSourceExecutor(
        private val failures: Set<ForecastSourceIdentity> = emptySet(),
        private val dwdHttpFailures: List<Int> = emptyList(),
        private val dwdReturnedRun: Instant? = null,
    ) : ForecastSourceExecutor {
        val modelRuns = java.util.Collections.synchronizedSet(linkedSetOf<Instant>())
        val noaaHours = mutableListOf<Int>()
        val ecmwfHours = mutableListOf<Int>()
        val dwdHours = mutableListOf<Int>()
        val dwdRuns = mutableListOf<Instant>()
        val openMeteoModels = mutableListOf<OpenMeteoModel>()

        override fun openMeteo(
            model: OpenMeteoModel,
            coordinate: ForecastCoordinate,
            location: ForecastLocation,
            generatedAt: Instant,
        ): SourceForecast {
            openMeteoModels += model
            val identity = ForecastSourceIdentity(ForecastProvider.OPEN_METEO, model.modelFamily)
            failIfRequested(identity)
            return forecast(
                provider = identity.provider,
                modelFamily = identity.modelFamily,
                modelRun = null,
                firstTime = Instant.parse("2026-09-14T13:00:00Z"),
                hours = 72,
            )
        }

        override fun noaa(
            modelRun: Instant,
            forecastHour: Int,
            coordinate: ForecastCoordinate,
            location: ForecastLocation,
            generatedAt: Instant,
        ): SourceForecast {
            modelRuns += modelRun
            noaaHours += forecastHour
            val identity = ForecastSourceIdentity(ForecastProvider.NOAA_NOMADS, ModelFamily.NOAA_GFS)
            failIfRequested(identity)
            return forecast(
                provider = identity.provider,
                modelFamily = identity.modelFamily,
                modelRun = modelRun,
                firstTime = modelRun.plusSeconds(forecastHour * 3600L),
                hours = 1,
            )
        }

        override fun ecmwf(
            modelRun: Instant,
            forecastHour: Int,
            coordinate: ForecastCoordinate,
            location: ForecastLocation,
            generatedAt: Instant,
        ): SourceForecast {
            modelRuns += modelRun
            ecmwfHours += forecastHour
            val identity = ForecastSourceIdentity(ForecastProvider.ECMWF_OPEN_DATA, ModelFamily.ECMWF_IFS)
            failIfRequested(identity)
            return forecast(
                provider = identity.provider,
                modelFamily = identity.modelFamily,
                modelRun = modelRun,
                firstTime = modelRun.plusSeconds(forecastHour * 3600L),
                hours = 1,
            )
        }

        override fun dwd(
            modelRun: Instant,
            forecastHour: Int,
            coordinate: ForecastCoordinate,
            location: ForecastLocation,
            generatedAt: Instant,
        ): SourceForecast {
            modelRuns += modelRun
            dwdHours += forecastHour
            dwdRuns += modelRun
            dwdHttpFailures.getOrNull(dwdRuns.lastIndex)?.let { status ->
                throw ForecastTransportFailure(
                    BoundedHttpsResult.Failure(BoundedHttpsFailureReason.INVALID_RESPONSE, status),
                    "DWD test",
                )
            }
            val identity = ForecastSourceIdentity(ForecastProvider.DWD_OPEN_DATA, ModelFamily.DWD_ICON)
            failIfRequested(identity)
            return forecast(
                provider = identity.provider,
                modelFamily = identity.modelFamily,
                modelRun = dwdReturnedRun ?: modelRun,
                firstTime = modelRun.plusSeconds(forecastHour * 3600L),
                hours = 1,
            )
        }

        private fun failIfRequested(identity: ForecastSourceIdentity) {
            if (identity in failures) throw IllegalStateException("planned test failure")
        }

        private fun forecast(
            provider: ForecastProvider,
            modelFamily: ModelFamily,
            modelRun: Instant?,
            firstTime: Instant,
            hours: Int,
        ): SourceForecast = SourceForecast(
            origin = ForecastOrigin(
                provider = provider,
                modelFamily = modelFamily,
                modelRun = modelRun,
                generatedAt = generatedAt,
            ),
            location = location,
            hourly = List(hours) { index ->
                HourlyWeatherPoint(
                    time = firstTime.plusSeconds(index * 3600L),
                    temperatureC = 10.0 + modelFamily.ordinal,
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
                    condition = WeatherCondition.UNKNOWN,
                )
            },
        )
    }
}
