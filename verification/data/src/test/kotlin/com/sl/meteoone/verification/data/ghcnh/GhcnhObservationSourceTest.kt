package com.sl.meteoone.verification.data.ghcnh

import com.sl.meteoone.core.network.BoundedHttpsCall
import com.sl.meteoone.core.network.BoundedHttpsRequest
import com.sl.meteoone.core.network.BoundedHttpsResponse
import com.sl.meteoone.core.network.BoundedHttpsResult
import com.sl.meteoone.core.network.BoundedHttpsTransport
import java.net.URI
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class GhcnhObservationSourceTest {
    @Test
    fun requestPlannerBindsExactNceiStationYearAndBound() {
        val request = GhcnhObservationRequestPlanner.plan("RSM00026063", 2026)

        assertEquals("https", request.uri.scheme)
        assertEquals(GHCNH_HOST, request.uri.host)
        assertEquals(
            "$GHCNH_OBSERVATION_ROOT_PATH/2026/psv/GHCNh_RSM00026063_2026.psv",
            request.uri.path,
        )
        assertEquals(GHCNH_OBSERVATION_MAX_RESPONSE_BYTES, request.maxResponseBytes)

        assertFailsWith<IllegalArgumentException> {
            request.copy(
                uri = URI.create(
                    "https://example.com$GHCNH_OBSERVATION_ROOT_PATH/2026/psv/" +
                        "GHCNh_RSM00026063_2026.psv",
                ),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            request.copy(
                uri = URI.create(
                    "https://$GHCNH_HOST$GHCNH_OBSERVATION_ROOT_PATH/2025/psv/" +
                        "GHCNh_RSM00026063_2025.psv",
                ),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            request.copy(
                maxResponseBytes = GHCNH_OBSERVATION_MAX_RESPONSE_BYTES + 1,
            )
        }
    }

    @Test
    fun preservesExactHyphenAndMixedCaseIdentifiersAcrossRequestAndObservationParsing() {
        listOf("ACU55-00189", "USUabc_d-12").forEach { id ->
            val transport = RecordingTransport {
                success(fixture(id, "2026-09-20T12:00:00Z", "11.2", "5"))
            }
            val result = GhcnhObservationSource(transport).observations(
                listOf(candidate(id, 1.0)),
                Instant.parse("2026-09-20T00:00:00Z"),
                Instant.parse("2026-09-21T00:00:00Z"),
            )
            val series = assertIs<GhcnhObservationsResult.Available>(result).series
            assertEquals(id, series.station.stationId)
            assertEquals(id, series.evidence.single().stationId)
            assertEquals("$GHCNH_OBSERVATION_ROOT_PATH/2026/psv/GHCNh_${id}_2026.psv",
                transport.requests.single().uri.rawPath)
        }
    }

    @Test
    fun unsafeAndEncodedStationPathsRemainRejected() {
        listOf("USUabc/d-12", "USUabc.d-12", "USUabc%d-12", "USUabc\\d-12", "USUabc d-12").forEach { id ->
            assertFailsWith<IllegalArgumentException> { GhcnhObservationRequestPlanner.plan(id, 2026) }
            assertFailsWith<IllegalArgumentException> { candidate(id, 1.0) }
        }
        val request = GhcnhObservationRequestPlanner.plan("USUabc_d-12", 2026)
        assertFailsWith<IllegalArgumentException> {
            request.copy(uri = URI.create(request.uri.toASCIIString().replace("abc_d-12", "abc%5Fd-12")))
        }
    }

    @Test
    fun fallsBackWhenNearestStationHasNoUsableRequestedPeriodEvidence() {
        val transport = RecordingTransport { request ->
            val station = stationFromPath(request.uri.path)
            when (station) {
                "RSM00026063" -> success(
                    fixture(
                        stationId = station,
                        date = "2026-09-20T12:00:00Z",
                        temperature = "99.0",
                        quality = "2",
                    ),
                )
                "USW00094846" -> success(
                    fixture(
                        stationId = station,
                        date = "2026-09-20T12:00:00Z",
                        temperature = "11.2",
                        quality = "5",
                    ),
                )
                else -> success("not found", 404)
            }
        }

        val result = GhcnhObservationSource(transport).observations(
            candidates = listOf(
                candidate("RSM00026063", 1.0),
                candidate("USW00094846", 2.0),
            ),
            startInclusive = Instant.parse("2026-09-20T00:00:00Z"),
            endExclusive = Instant.parse("2026-09-21T00:00:00Z"),
        )

        val available = assertIs<GhcnhObservationsResult.Available>(result)
        assertEquals("USW00094846", available.series.station.stationId)
        assertEquals(11.2, available.series.surfaceObservations.single().temperatureC)
        assertEquals(
            listOf("RSM00026063", "USW00094846"),
            transport.requests.map { stationFromPath(it.uri.path) },
        )
        assertTrue(
            transport.requests.all {
                it.uri.scheme == "https" &&
                    it.uri.host == GHCNH_HOST &&
                    it.maxResponseBytes == GHCNH_OBSERVATION_MAX_RESPONSE_BYTES
            },
        )
    }

    @Test
    fun crossesYearBoundaryUsingOnlyExactOverlappingYearFiles() {
        val transport = RecordingTransport { request ->
            if (request.uri.path.contains("/2025/")) {
                success("not found", 404)
            } else {
                success(
                    fixture(
                        stationId = "RSM00026063",
                        date = "2026-01-01T00:00:00Z",
                        temperature = "-3.0",
                        quality = "5",
                    ),
                )
            }
        }

        val result = GhcnhObservationSource(transport).observations(
            candidates = listOf(candidate("RSM00026063", 1.0)),
            startInclusive = Instant.parse("2025-12-31T23:00:00Z"),
            endExclusive = Instant.parse("2026-01-01T01:00:00Z"),
        )

        assertIs<GhcnhObservationsResult.Available>(result)
        assertEquals(
            listOf(2025, 2026),
            transport.requests.map { request ->
                request.uri.path
                    .substringAfter("$GHCNH_OBSERVATION_ROOT_PATH/")
                    .substringBefore("/")
                    .toInt()
            },
        )
    }

    @Test
    fun malformedOrFailedCandidatesEndAsExplicitUnavailable() {
        val malformed = RecordingTransport {
            success("Station_ID|Date\nRSM00026063|not-a-date")
        }
        assertEquals(
            GhcnhObservationsResult.Unavailable,
            GhcnhObservationSource(malformed).observations(
                listOf(candidate("RSM00026063", 1.0)),
                Instant.parse("2026-09-20T00:00:00Z"),
                Instant.parse("2026-09-21T00:00:00Z"),
            ),
        )

        val failed = RecordingTransport {
            BoundedHttpsResult.Failure(
                com.sl.meteoone.core.network.BoundedHttpsFailureReason.IO,
            )
        }
        assertEquals(
            GhcnhObservationsResult.Unavailable,
            GhcnhObservationSource(failed).observations(
                listOf(candidate("RSM00026063", 1.0)),
                Instant.parse("2026-09-20T00:00:00Z"),
                Instant.parse("2026-09-21T00:00:00Z"),
            ),
        )
    }

    @Test
    fun oversizedYearFallsBackToStableRangesAndRetainsOnlyRequestedWindow() {
        val station = "RSM00026063"
        val first = fixture(station, "2026-09-20T12:00:00Z", "11.2", "5")
        val outside = fixture(station, "2026-09-21T12:00:00Z", "9.0", "5").substringAfter('\n')
        val bytes = "$first\n$outside".encodeToByteArray()
        val issues = mutableListOf<GhcnhDiagnosticIssue>()
        val transport = RecordingTransport { request ->
            if ("Range" !in request.headers) {
                BoundedHttpsResult.Failure(com.sl.meteoone.core.network.BoundedHttpsFailureReason.RESPONSE_TOO_LARGE)
            } else {
                BoundedHttpsResult.Success(BoundedHttpsResponse(
                    206,
                    mapOf("Content-Range" to listOf("bytes 0-${bytes.lastIndex}/${bytes.size}"),
                        "ETag" to listOf("\"stable\"")),
                    bytes,
                ))
            }
        }
        val result = GhcnhObservationSource(transport, issues::add).observations(
            listOf(candidate(station, 1.0)),
            Instant.parse("2026-09-20T00:00:00Z"),
            Instant.parse("2026-09-21T00:00:00Z"),
        )
        val available = assertIs<GhcnhObservationsResult.Available>(result)
        assertEquals(11.2, available.series.surfaceObservations.single().temperatureC)
        assertEquals(1, available.series.evidence.size)
        assertTrue(issues.isEmpty())
        assertEquals(2, transport.requests.size)
    }

    @Test
    fun lateRangeFailureDiscardsAlreadyParsedRows() {
        val station = "RSM00026063"
        val chunkSize = 4 * 1024 * 1024
        val fixture = fixture(station, "2026-09-20T12:00:00Z", "11.2", "5").encodeToByteArray()
        val firstChunk = ByteArray(chunkSize) { 32 }.apply {
            fixture.copyInto(this)
            this[fixture.size] = 10
            for (index in 32_767 until size step 32_768) this[index] = 10
        }
        val issues = mutableListOf<GhcnhDiagnosticIssue>()
        val transport = RecordingTransport { request ->
            when (request.headers["Range"]) {
                null -> BoundedHttpsResult.Failure(com.sl.meteoone.core.network.BoundedHttpsFailureReason.RESPONSE_TOO_LARGE)
                "bytes=0-${chunkSize - 1}" -> BoundedHttpsResult.Success(BoundedHttpsResponse(
                    206,
                    mapOf("Content-Range" to listOf("bytes 0-${chunkSize - 1}/${chunkSize + 1}"),
                        "ETag" to listOf("\"stable\"")),
                    firstChunk,
                ))
                else -> success("", 412)
            }
        }
        assertEquals(GhcnhObservationsResult.Unavailable, GhcnhObservationSource(transport, issues::add).observations(
            listOf(candidate(station, 1.0)),
            Instant.parse("2026-09-20T00:00:00Z"),
            Instant.parse("2026-09-21T00:00:00Z"),
        ))
        assertEquals(GhcnhDiagnosticIssue(GhcnhDiagnosticStage.YEAR_DOWNLOAD, GhcnhDiagnosticReason.HTTP_STATUS, 412, GhcnhEndpoint.NCEI),
            issues.single())
        assertEquals("\"stable\"", transport.requests.last().headers["If-Match"])
    }

    @Test
    fun missingYearsAdvanceAcrossRefreshesWithoutIncreasingFiveCandidateBudget() {
        val candidates = (1..7).map { candidate("USW${it.toString().padStart(8, '0')}", it.toDouble()) }
        val available = candidates[5].station.stationId
        val issues = mutableListOf<GhcnhDiagnosticIssue>()
        val transport = RecordingTransport { request ->
            if (stationFromPath(request.uri.path) == available) {
                success(fixture(available, "2026-09-20T12:00:00Z", "11.2", "5"))
            } else success("missing", 404)
        }
        var now = Instant.parse("2026-09-20T13:00:00Z")
        val source = GhcnhObservationSource(transport, issues::add, now = { now })
        val start = Instant.parse("2026-09-20T00:00:00Z")
        val end = Instant.parse("2026-09-21T00:00:00Z")
        assertEquals(GhcnhObservationsResult.Unavailable, source.observations(candidates, start, end))
        assertEquals(5, transport.requests.size)
        assertEquals(available, assertIs<GhcnhObservationsResult.Available>(
            source.observations(candidates, start, end),
        ).series.station.stationId)
        assertEquals(6, transport.requests.size)
        assertEquals(5, issues.count { it.reason == GhcnhDiagnosticReason.RECENTLY_MISSING })
        now = now.plusSeconds(3600)
        assertEquals(GhcnhObservationsResult.Unavailable, source.observations(candidates, start, end))
        assertEquals(11, transport.requests.size)
    }

    @Test
    fun unsuccessfulNon404CandidatesYieldToUntriedStationsWithinSameBound() {
        val candidates = (1..7).map { candidate("USW${it.toString().padStart(8, '0')}", it.toDouble()) }
        val available = candidates[5].station.stationId
        val ids = candidates.map { it.station.stationId }
        val transport = RecordingTransport { request ->
            val id = stationFromPath(request.uri.path)
            when (id) {
                available -> success(fixture(id, "2026-09-20T12:00:00Z", "11.2", "5"))
                ids[1] -> BoundedHttpsResult.Failure(com.sl.meteoone.core.network.BoundedHttpsFailureReason.IO)
                ids[2] -> success("missing", 404)
                else -> success(fixture(id, "2026-09-20T12:00:00Z", "99.0", "2"))
            }
        }
        var now = Instant.parse("2026-09-20T13:00:00Z")
        val source = GhcnhObservationSource(transport, now = { now })
        val start = Instant.parse("2026-09-20T00:00:00Z")
        val end = Instant.parse("2026-09-21T00:00:00Z")
        assertEquals(GhcnhObservationsResult.Unavailable, source.observations(candidates, start, end))
        assertEquals(ids.take(5), transport.requests.map { stationFromPath(it.uri.path) })
        now = now.plusSeconds(60)
        assertEquals(available, assertIs<GhcnhObservationsResult.Available>(
            source.observations(candidates, start, end),
        ).series.station.stationId)
        assertEquals(ids.take(6), transport.requests.map { stationFromPath(it.uri.path) })
        now = now.plusSeconds(3600)
        assertEquals(GhcnhObservationsResult.Unavailable, source.observations(candidates, start, end))
        assertEquals(ids.take(5), transport.requests.takeLast(5).map { stationFromPath(it.uri.path) })
    }

    @Test
    fun failedStationRemainsRetryableWhenNoUntriedCandidateExists() {
        val station = "RSM00026063"
        var attempts = 0
        val transport = RecordingTransport {
            attempts++
            success(fixture(station, "2026-09-20T12:00:00Z", "11.2", if (attempts == 1) "2" else "5"))
        }
        val source = GhcnhObservationSource(transport, now = { Instant.parse("2026-09-20T13:00:00Z") })
        val start = Instant.parse("2026-09-20T00:00:00Z")
        val end = Instant.parse("2026-09-21T00:00:00Z")
        val candidates = listOf(candidate(station, 1.0))
        assertEquals(GhcnhObservationsResult.Unavailable, source.observations(candidates, start, end))
        assertIs<GhcnhObservationsResult.Available>(source.observations(candidates, start, end))
        assertEquals(2, transport.requests.size)
    }

    @Test
    fun noddYearTransportFailureFallsBackBut404AndCancellationDoNot() {
        val station = "RSM00026063"
        val start = Instant.parse("2026-09-20T00:00:00Z")
        val end = Instant.parse("2026-09-21T00:00:00Z")
        val issues = mutableListOf<GhcnhDiagnosticIssue>()
        val transport = RecordingTransport { request ->
            if (request.uri.host == GhcnhEndpoint.NODD.host) {
                BoundedHttpsResult.Failure(com.sl.meteoone.core.network.BoundedHttpsFailureReason.IO)
            } else success(fixture(station, "2026-09-20T12:00:00Z", "11.2", "5"))
        }
        val source = GhcnhObservationSource(transport, issues::add, endpoints = GHCNH_PRODUCTION_ENDPOINTS)
        assertIs<GhcnhObservationsResult.Available>(source.observations(listOf(candidate(station, 1.0)), start, end))
        assertEquals(listOf(GhcnhEndpoint.NODD.host, GHCNH_HOST), transport.requests.map { it.uri.host })
        assertEquals("/hourly/access/by-year/2026/psv/GHCNh_${station}_2026.psv", transport.requests.first().uri.rawPath)
        assertEquals(GhcnhEndpoint.NODD, issues.single().endpoint)
        val mirror = GhcnhObservationRequestPlanner.plan(station, 2026, GhcnhEndpoint.NODD)
        assertFailsWith<IllegalArgumentException> { mirror.copy(endpoint = GhcnhEndpoint.NCEI) }
        listOf(
            success("missing", 404),
            BoundedHttpsResult.Failure(com.sl.meteoone.core.network.BoundedHttpsFailureReason.CANCELLED),
            success("rate limited", 429),
        ).forEach { failure ->
            val failing = RecordingTransport { failure }
            assertEquals(GhcnhObservationsResult.Unavailable,
                GhcnhObservationSource(failing, endpoints = GHCNH_PRODUCTION_ENDPOINTS)
                    .observations(listOf(candidate(station, 1.0)), start, end))
            assertEquals(1, failing.requests.size)
        }
    }

    @Test
    fun mirror404AfterPrimaryIoDoesNotSuppressRecoveringPrimary() {
        val station = "RSM00026063"
        val start = Instant.parse("2026-09-20T00:00:00Z")
        val end = Instant.parse("2026-09-21T00:00:00Z")
        val candidates = listOf(candidate(station, 1.0))
        val issues = mutableListOf<GhcnhDiagnosticIssue>()
        var recovering = false
        val transport = RecordingTransport { request ->
            when {
                request.uri.host == GhcnhEndpoint.NCEI.host -> success("missing", 404)
                recovering -> success(fixture(station, "2026-09-20T12:00:00Z", "11.2", "5"))
                else -> BoundedHttpsResult.Failure(com.sl.meteoone.core.network.BoundedHttpsFailureReason.IO)
            }
        }
        val source = GhcnhObservationSource(
            transport, issues::add, endpoints = GHCNH_PRODUCTION_ENDPOINTS,
            now = { Instant.parse("2026-09-20T13:00:00Z") },
        )
        assertEquals(GhcnhObservationsResult.Unavailable, source.observations(candidates, start, end))
        recovering = true
        assertEquals(station, assertIs<GhcnhObservationsResult.Available>(
            source.observations(candidates, start, end),
        ).series.station.stationId)
        assertEquals(listOf(GhcnhEndpoint.NODD.host, GHCNH_HOST, GhcnhEndpoint.NODD.host),
            transport.requests.map { it.uri.host })
        assertEquals(2, issues.size)
        assertEquals(GhcnhDiagnosticReason.IO, issues[0].reason)
        assertEquals(404, issues[1].httpStatus)
        assertTrue(issues.none { it.reason == GhcnhDiagnosticReason.RECENTLY_MISSING })
    }

    @Test
    fun primary404StillSuppressesRepeatedRequestsWithinTtl() {
        val station = "RSM00026063"
        val issues = mutableListOf<GhcnhDiagnosticIssue>()
        val transport = RecordingTransport { success("missing", 404) }
        val source = GhcnhObservationSource(
            transport, issues::add, endpoints = GHCNH_PRODUCTION_ENDPOINTS,
            now = { Instant.parse("2026-09-20T13:00:00Z") },
        )
        repeat(2) {
            assertEquals(GhcnhObservationsResult.Unavailable, source.observations(
                listOf(candidate(station, 1.0)),
                Instant.parse("2026-09-20T00:00:00Z"),
                Instant.parse("2026-09-21T00:00:00Z"),
            ))
        }
        assertEquals(listOf(GhcnhEndpoint.NODD.host), transport.requests.map { it.uri.host })
        assertEquals(GhcnhDiagnosticReason.RECENTLY_MISSING, issues.last().reason)
    }

    @Test
    fun noddRangeIoFailureRestartsWholeYearOnNceiWithoutCrossHostValidator() {
        val station = "RSM00026063"
        val body = fixture(station, "2026-09-20T12:00:00Z", "11.2", "5")
        val transport = RecordingTransport { request ->
            if (request.uri.host == GhcnhEndpoint.NODD.host) {
                if ("Range" in request.headers) {
                    BoundedHttpsResult.Failure(com.sl.meteoone.core.network.BoundedHttpsFailureReason.IO)
                } else BoundedHttpsResult.Failure(com.sl.meteoone.core.network.BoundedHttpsFailureReason.RESPONSE_TOO_LARGE)
            } else {
                check(request.headers.isEmpty())
                success(body)
            }
        }
        assertIs<GhcnhObservationsResult.Available>(
            GhcnhObservationSource(transport, endpoints = GHCNH_PRODUCTION_ENDPOINTS).observations(
                listOf(candidate(station, 1.0)), Instant.parse("2026-09-20T00:00:00Z"),
                Instant.parse("2026-09-21T00:00:00Z"),
            ),
        )
        assertEquals(listOf(GhcnhEndpoint.NODD.host, GhcnhEndpoint.NODD.host, GHCNH_HOST),
            transport.requests.map { it.uri.host })
    }

    @Test
    fun candidateAndRetentionBudgetsAreHardBounded() {
        val source = GhcnhObservationSource(
            RecordingTransport { success("not used", 500) },
        )

        assertFailsWith<IllegalArgumentException> {
            source.observations(
                candidates = (1..21).map { index ->
                    candidate("USW${index.toString().padStart(8, '0')}", index.toDouble())
                },
                startInclusive = Instant.parse("2026-01-01T00:00:00Z"),
                endExclusive = Instant.parse("2026-01-02T00:00:00Z"),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            source.observations(
                candidates = listOf(candidate("RSM00026063", 1.0)),
                startInclusive = Instant.parse("2026-01-01T00:00:00Z"),
                endExclusive = Instant.parse("2026-07-01T00:00:00Z"),
            )
        }
    }

    private class RecordingTransport(
        private val responder: (BoundedHttpsRequest) -> BoundedHttpsResult,
    ) : BoundedHttpsTransport {
        val requests = mutableListOf<BoundedHttpsRequest>()

        override fun newCall(request: BoundedHttpsRequest): BoundedHttpsCall {
            requests += request
            return object : BoundedHttpsCall {
                override fun execute(): BoundedHttpsResult = responder(request)
                override fun cancel() = Unit
            }
        }
    }

    private fun success(
        body: String,
        statusCode: Int = 200,
    ): BoundedHttpsResult.Success = BoundedHttpsResult.Success(
        BoundedHttpsResponse(
            statusCode = statusCode,
            headers = emptyMap(),
            body = body.toByteArray(),
        ),
    )

    private fun stationFromPath(path: String): String =
        path.substringAfter("/GHCNh_").substringBeforeLast("_")

    private fun candidate(
        id: String,
        distanceKm: Double,
    ): GhcnhStationCandidate = GhcnhStationCandidate(
        station = GhcnhStationMetadata(
            stationId = id,
            latitude = 59.9667,
            longitude = 30.3,
            elevationMeters = 4.0,
            state = null,
            name = id,
            gsn = false,
            hcnCrn = null,
            wmoId = null,
            icao = null,
        ),
        distanceKm = distanceKm,
        elevationDeltaMeters = null,
    )

    private fun fixture(
        stationId: String,
        date: String,
        temperature: String,
        quality: String,
    ): String {
        val header = listOf(
            "Station_ID",
            "Date",
            "Year",
            "Month",
            "Day",
            "Hour",
            "Minute",
            "Latitude",
            "Longitude",
            "Elevation",
            "temperature",
            "temperature_Measurement_Code",
            "temperature_Quality_Code",
            "temperature_Report_Type",
            "temperature_Source_Code",
            "temperature_Source_Station_ID",
        ).joinToString("|")
        val timestamp = Instant.parse(date).atOffset(java.time.ZoneOffset.UTC)
        val row = listOf(
            stationId,
            date,
            timestamp.year.toString(),
            timestamp.monthValue.toString(),
            timestamp.dayOfMonth.toString(),
            timestamp.hour.toString(),
            timestamp.minute.toString(),
            "59.9667",
            "30.3000",
            "4.0",
            temperature,
            "",
            quality,
            "METAR",
            "220",
            "26063-99999",
        ).joinToString("|")
        return "$header\n$row"
    }
}
