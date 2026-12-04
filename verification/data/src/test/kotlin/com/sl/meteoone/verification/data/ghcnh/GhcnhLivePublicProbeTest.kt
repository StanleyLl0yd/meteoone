package com.sl.meteoone.verification.data.ghcnh

import com.sl.meteoone.core.model.ForecastCoordinate
import com.sl.meteoone.core.network.BoundedHttpsCall
import com.sl.meteoone.core.network.BoundedHttpsFailureReason
import com.sl.meteoone.core.network.BoundedHttpsRequest
import com.sl.meteoone.core.network.BoundedHttpsResult
import com.sl.meteoone.core.network.BoundedHttpsTransport
import com.sl.meteoone.core.network.DefaultBoundedHttpsTransport
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class GhcnhLivePublicProbeTest {
    private val stationId = "USW00003812"

    @Test
    fun fullPublicCatalogAndRecentProductionSource() {
        val catalog = catalogText()
        val rows = catalog.lineSequence().filter { it.isNotBlank() }.toList()
        val stations = GhcnhStationListParser.parse(catalog)
        val locatableRows = rows.filter { it.substring(12, 20).trim().toDouble() in -90.0..90.0 }
        val excluded = rows.size - locatableRows.size
        assertTrue(excluded in 0..2)
        assertEquals(locatableRows.size, stations.size)
        assertEquals(stations.size, stations.map { it.stationId }.distinct().size)
        assertTrue(stations.all { it.latitude in -90.0..90.0 && it.longitude in -180.0..180.0 })
        println("GHCNH_CATALOG_INPUT rows=${rows.size} excludedUnlocatable=$excluded")
        assertTrue(stations.size >= 38_000)
        assertTrue(stations.any { it.stationId == stationId })
        assertEquals(locatableRows.map { it.take(11) }, stations.map { it.stationId })
        println("GHCNH_CATALOG_PASS rows=${stations.size} hyphen=${stations.count { '-' in it.stationId }} underscore=${stations.count { '_' in it.stationId }} lowercase=${stations.count { it.stationId.any(Char::isLowerCase) }} missingElevation=${stations.count { it.elevationMeters == null }}")
        val issues = mutableListOf<GhcnhDiagnosticIssue>()
        val ranked = assertIs<GhcnhStationCandidatesResult.Available>(
            GhcnhStationCandidateSource.default(issues::add).candidates(ForecastCoordinate(35.4, -82.5), 646),
        )
        assertTrue(ranked.candidates.isNotEmpty())
        assertTrue(issues.isEmpty())
        println("GHCNH_RANKED candidates=${ranked.candidates.size}")
        val start = Instant.parse("2026-11-03T00:00:00Z")
        val end = Instant.parse("2026-12-03T00:00:00Z")
        val result = GhcnhObservationSource.default(issues::add).observations(ranked.candidates, start, end)
        println("GHCNH_RECENT result=${result.javaClass.simpleName} issues=$issues")
        val series = assertIs<GhcnhObservationsResult.Available>(result).series
        assertTrue(ranked.candidates.any { it.station.stationId == series.station.stationId })
        assertTrue(series.evidence.all { !it.observedAt.isBefore(start) && it.observedAt.isBefore(end) })
        assertTrue(series.surfaceObservations.any { it.temperatureC != null })
        val latest = series.evidence.maxOf { it.observedAt }
        println("GHCNH_RECENT_PASS evidence=${series.evidence.size} surface=${series.surfaceObservations.size} temperature=${series.surfaceObservations.count { it.temperatureC != null }} precipitation=${series.precipitationObservations.size} latest=$latest")
        assertTrue(!latest.isBefore(end.minusSeconds(7 * 86400L)), "recent observation evidence is stale")
    }

    @Test
    fun oversizedAnnualFileThroughProductionSource() {
        val stationLine = catalogText().lineSequence().single { it.startsWith("$stationId ") }
        println("GHCNH_CATALOG_PUBLIC_STATION raw=$stationLine len=${stationLine.length}")
        val station = GhcnhStationListParser.parse(stationLine).single()
        val delegate = DefaultBoundedHttpsTransport()
        val issues = mutableListOf<GhcnhDiagnosticIssue>()
        var ordinaryTooLarge = 0
        var ranges = 0
        var rangeBytes = 0L
        val transport = BoundedHttpsTransport { request ->
            val call = delegate.newCall(request)
            object : BoundedHttpsCall {
                override fun execute(): BoundedHttpsResult {
                    val result = call.execute()
                    if ("Range" in request.headers) {
                        ranges++
                        if (result is BoundedHttpsResult.Success && result.response.statusCode == 206) {
                            rangeBytes += result.response.body.size
                        }
                    } else if (result is BoundedHttpsResult.Failure &&
                        result.reason == BoundedHttpsFailureReason.RESPONSE_TOO_LARGE
                    ) {
                        ordinaryTooLarge++
                    }
                    return result
                }
                override fun cancel() = call.cancel()
            }
        }
        val start = Instant.parse("2026-01-01T00:00:00Z")
        val end = Instant.parse("2026-01-31T00:00:00Z")
        val started = System.nanoTime()
        val result = GhcnhObservationSource(transport, issues::add).observations(
            listOf(GhcnhStationCandidate(station, 0.0, null)), start, end,
        )
        println("GHCNH_SOURCE ordinaryTooLarge=$ordinaryTooLarge ranges=$ranges bytes=$rangeBytes elapsedMs=${(System.nanoTime() - started) / 1_000_000} issues=$issues")
        val series = assertIs<GhcnhObservationsResult.Available>(result).series
        assertEquals(1, ordinaryTooLarge)
        assertTrue(ranges in 2..16)
        assertTrue(rangeBytes > GHCNH_OBSERVATION_MAX_RESPONSE_BYTES)
        assertTrue(issues.isEmpty())
        assertTrue(series.evidence.isNotEmpty())
        assertTrue(series.evidence.all { !it.observedAt.isBefore(start) && it.observedAt.isBefore(end) })
        assertTrue(series.surfaceObservations.any { it.temperatureC != null })
        println("GHCNH_NORMALIZED evidence=${series.evidence.size} surface=${series.surfaceObservations.size} temperature=${series.surfaceObservations.count { it.temperatureC != null }} precipitation=${series.precipitationObservations.size}")
    }

    private fun catalogText(): String {
        val request = GhcnhStationListRequestPlanner.plan()
        val response = assertIs<BoundedHttpsResult.Success>(
            DefaultBoundedHttpsTransport().newCall(
                BoundedHttpsRequest(request.uri, request.maxResponseBytes),
            ).execute(),
        ).response
        assertEquals(200, response.statusCode)
        return decodeObservationUtf8(response.body).removePrefix("\uFEFF")
    }
}
