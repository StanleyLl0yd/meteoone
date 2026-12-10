package com.sl.meteoone.verification.data.ghcnh

import com.sl.meteoone.core.model.ForecastCoordinate
import com.sl.meteoone.core.network.BoundedHttpsRequest
import com.sl.meteoone.core.network.BoundedHttpsResult
import com.sl.meteoone.core.network.BoundedHttpsTransport
import com.sl.meteoone.core.network.DefaultBoundedHttpsTransport
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.Instant

sealed interface GhcnhStationCandidatesResult {
    data class Available(
        val candidates: List<GhcnhStationCandidate>,
    ) : GhcnhStationCandidatesResult

    data object Unavailable : GhcnhStationCandidatesResult
}

class GhcnhStationCandidateSource internal constructor(
    private val transport: BoundedHttpsTransport,
    private val ranker: GhcnhStationCandidateRanker = GhcnhStationCandidateRanker(maxCandidates = GHCNH_CANDIDATE_POOL_SIZE),
    private val onIssue: (GhcnhDiagnosticIssue) -> Unit = {},
    private val endpoints: List<GhcnhEndpoint> = listOf(GhcnhEndpoint.NCEI),
    private val now: () -> Instant = Instant::now,
) {
    init {
        require(endpoints.isNotEmpty() && endpoints.size == endpoints.distinct().size)
    }

    private data class CachedCandidates(
        val target: ForecastCoordinate,
        val elevation: Int?,
        val years: IntRange?,
        val fetchedAt: Instant,
        val result: GhcnhStationCandidatesResult.Available,
    )

    @Volatile private var cached: CachedCandidates? = null

    fun candidates(
        target: ForecastCoordinate,
        targetElevationMeters: Int?,
        availabilityYears: IntRange? = null,
    ): GhcnhStationCandidatesResult {
        val current = now()
        cached?.let {
            if (it.target == target && it.elevation == targetElevationMeters && it.years == availabilityYears &&
                !current.isBefore(it.fetchedAt) && current.isBefore(it.fetchedAt.plus(Duration.ofHours(1)))
            ) return it.result
        }
        val catalog = downloadCatalog() ?: return GhcnhStationCandidatesResult.Unavailable

        val stations = try {
            GhcnhStationListParser.parse(decodeStrictUtf8(catalog.second))
        } catch (_: IllegalArgumentException) {
            onIssue(GhcnhDiagnosticIssue(GhcnhDiagnosticStage.CATALOG_PARSE, GhcnhDiagnosticReason.INVALID_DATA, endpoint = catalog.first))
            return GhcnhStationCandidatesResult.Unavailable
        } catch (_: java.nio.charset.CharacterCodingException) {
            onIssue(GhcnhDiagnosticIssue(GhcnhDiagnosticStage.CATALOG_PARSE, GhcnhDiagnosticReason.INVALID_DATA, endpoint = catalog.first))
            return GhcnhStationCandidatesResult.Unavailable
        }

        val eligible = ranker.rankAll(target, targetElevationMeters, stations)
        val ranked = if (availabilityYears == null) eligible.take(ranker.maxCandidates) else {
            GhcnhAnnualAvailability(transport, onIssue).prioritize(eligible, availabilityYears).take(ranker.maxCandidates)
        }
        if (ranked.isEmpty()) {
            onIssue(GhcnhDiagnosticIssue(GhcnhDiagnosticStage.STATION_SELECTION, GhcnhDiagnosticReason.NO_ELIGIBLE_STATIONS))
        }
        val result = GhcnhStationCandidatesResult.Available(ranked)
        cached = CachedCandidates(target, targetElevationMeters, availabilityYears, current, result)
        return result
    }

    private fun downloadCatalog(): Pair<GhcnhEndpoint, ByteArray>? {
        for (endpoint in endpoints) {
            val request = GhcnhStationListRequestPlanner.plan(endpoint)
            val issue = when (val result = transport.newCall(
                BoundedHttpsRequest(request.uri, request.maxResponseBytes),
            ).execute()) {
                is BoundedHttpsResult.Failure -> result.toGhcnhIssue(GhcnhDiagnosticStage.CATALOG_DOWNLOAD)
                is BoundedHttpsResult.Success -> {
                    if (result.response.statusCode == 200) return endpoint to result.response.body
                    ghcnhHttpIssue(GhcnhDiagnosticStage.CATALOG_DOWNLOAD, result.response.statusCode)
                }
            }
            onIssue(issue.copy(endpoint = endpoint))
            if (!issue.canFailOver(catalog = true)) break
        }
        return null
    }

    companion object {
        // Used by the Android repository's production verification composition.
        @Suppress("unused")
        fun default(onIssue: (GhcnhDiagnosticIssue) -> Unit = {}): GhcnhStationCandidateSource =
            GhcnhStationCandidateSource(DefaultBoundedHttpsTransport(), onIssue = onIssue, endpoints = GHCNH_PRODUCTION_ENDPOINTS)
    }
}

private fun decodeStrictUtf8(bytes: ByteArray): String =
    StandardCharsets.UTF_8
        .newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()
        .removePrefix("\uFEFF")
