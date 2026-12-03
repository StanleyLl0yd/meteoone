package com.sl.meteoone.verification.data.ghcnh

import com.sl.meteoone.core.model.ForecastCoordinate
import com.sl.meteoone.core.network.BoundedHttpsRequest
import com.sl.meteoone.core.network.BoundedHttpsResult
import com.sl.meteoone.core.network.BoundedHttpsTransport
import com.sl.meteoone.core.network.DefaultBoundedHttpsTransport
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

sealed interface GhcnhStationCandidatesResult {
    data class Available(
        val candidates: List<GhcnhStationCandidate>,
    ) : GhcnhStationCandidatesResult

    data object Unavailable : GhcnhStationCandidatesResult
}

class GhcnhStationCandidateSource internal constructor(
    private val transport: BoundedHttpsTransport,
    private val ranker: GhcnhStationCandidateRanker = GhcnhStationCandidateRanker(),
    private val onIssue: (GhcnhDiagnosticIssue) -> Unit = {},
) {
    fun candidates(
        target: ForecastCoordinate,
        targetElevationMeters: Int?,
    ): GhcnhStationCandidatesResult {
        val request = GhcnhStationListRequestPlanner.plan()
        val networkRequest = BoundedHttpsRequest(
            uri = request.uri,
            maxResponseBytes = request.maxResponseBytes,
        )
        val response = when (val result = transport.newCall(networkRequest).execute()) {
            is BoundedHttpsResult.Failure -> {
                onIssue(result.toGhcnhIssue(GhcnhDiagnosticStage.CATALOG_DOWNLOAD))
                return GhcnhStationCandidatesResult.Unavailable
            }
            is BoundedHttpsResult.Success -> result.response
        }
        if (response.statusCode != 200) {
            onIssue(ghcnhHttpIssue(GhcnhDiagnosticStage.CATALOG_DOWNLOAD, response.statusCode))
            return GhcnhStationCandidatesResult.Unavailable
        }

        val stations = try {
            GhcnhStationListParser.parse(decodeStrictUtf8(response.body))
        } catch (_: IllegalArgumentException) {
            onIssue(GhcnhDiagnosticIssue(GhcnhDiagnosticStage.CATALOG_PARSE, GhcnhDiagnosticReason.INVALID_DATA))
            return GhcnhStationCandidatesResult.Unavailable
        } catch (_: java.nio.charset.CharacterCodingException) {
            onIssue(GhcnhDiagnosticIssue(GhcnhDiagnosticStage.CATALOG_PARSE, GhcnhDiagnosticReason.INVALID_DATA))
            return GhcnhStationCandidatesResult.Unavailable
        }

        val ranked = ranker.rank(target, targetElevationMeters, stations)
        if (ranked.isEmpty()) {
            onIssue(GhcnhDiagnosticIssue(GhcnhDiagnosticStage.STATION_SELECTION, GhcnhDiagnosticReason.NO_ELIGIBLE_STATIONS))
        }
        return GhcnhStationCandidatesResult.Available(ranked)
    }

    companion object {
        // Used by the Android repository's production verification composition.
        @Suppress("unused")
        fun default(onIssue: (GhcnhDiagnosticIssue) -> Unit = {}): GhcnhStationCandidateSource =
            GhcnhStationCandidateSource(DefaultBoundedHttpsTransport(), onIssue = onIssue)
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
