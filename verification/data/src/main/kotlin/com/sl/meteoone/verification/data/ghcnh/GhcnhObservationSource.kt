package com.sl.meteoone.verification.data.ghcnh

import com.sl.meteoone.core.network.BoundedHttpsRequest
import com.sl.meteoone.core.network.BoundedHttpsFailureReason
import com.sl.meteoone.core.network.BoundedHttpsResult
import com.sl.meteoone.core.network.BoundedHttpsTransport
import com.sl.meteoone.core.network.DefaultBoundedHttpsTransport
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

private const val MAX_OBSERVATION_CANDIDATES = 5
private val MAX_OBSERVATION_WINDOW: Duration = Duration.ofDays(180)

class GhcnhObservationSource internal constructor(
    private val transport: BoundedHttpsTransport,
    private val onIssue: (GhcnhDiagnosticIssue) -> Unit = {},
) {
    fun observations(
        candidates: List<GhcnhStationCandidate>,
        startInclusive: Instant,
        endExclusive: Instant,
    ): GhcnhObservationsResult {
        require(candidates.size <= MAX_OBSERVATION_CANDIDATES) {
            "GHCNh observation candidate count exceeds the production fallback bound"
        }
        require(candidates.map { it.station.stationId }.distinct().size == candidates.size) {
            "GHCNh observation candidates must have unique station ids"
        }
        require(startInclusive.isBefore(endExclusive)) {
            "GHCNh observation window start must precede end"
        }
        require(Duration.between(startInclusive, endExclusive) <= MAX_OBSERVATION_WINDOW) {
            "GHCNh observation window exceeds the 180-day verification retention bound"
        }
        if (candidates.isEmpty()) return GhcnhObservationsResult.Unavailable

        val years = requestedYears(startInclusive, endExclusive)
        candidates.forEach { candidate ->
            val raw = ArrayList<GhcnhRawObservation>()
            var parsedYear = false
            years.forEach { year ->
                fetchYear(candidate.station.stationId, year, startInclusive, endExclusive)?.let {
                    parsedYear = true
                    raw.addAll(it)
                }
            }
            val series = try {
                GhcnhObservationNormalizer.normalize(
                    candidate = candidate,
                    observations = raw,
                    startInclusive = startInclusive,
                    endExclusive = endExclusive,
                )
            } catch (error: IllegalArgumentException) {
                onIssue(GhcnhDiagnosticIssue(GhcnhDiagnosticStage.NORMALIZATION, GhcnhDiagnosticReason.INVALID_DATA))
                throw error
            }
            if (series.hasUsableEvidence) {
                return GhcnhObservationsResult.Available(series)
            }
            if (parsedYear) {
                onIssue(GhcnhDiagnosticIssue(GhcnhDiagnosticStage.NORMALIZATION, GhcnhDiagnosticReason.NO_USABLE_OBSERVATIONS))
            }
        }
        return GhcnhObservationsResult.Unavailable
    }

    private fun fetchYear(
        stationId: String,
        year: Int,
        startInclusive: Instant,
        endExclusive: Instant,
    ): List<GhcnhRawObservation>? {
        val request = GhcnhObservationRequestPlanner.plan(stationId, year)
        val response = when (
            val result = transport.newCall(
                BoundedHttpsRequest(
                    uri = request.uri,
                    maxResponseBytes = request.maxResponseBytes,
                ),
            ).execute()
        ) {
            is BoundedHttpsResult.Failure -> {
                if (result.reason == BoundedHttpsFailureReason.RESPONSE_TOO_LARGE) {
                    return parseYear(stationId, year, startInclusive, endExclusive) {
                        GhcnhRangeReader(transport).lines(request)
                    }
                }
                onIssue(result.toGhcnhIssue(GhcnhDiagnosticStage.YEAR_DOWNLOAD))
                return null
            }
            is BoundedHttpsResult.Success -> result.response
        }
        if (response.statusCode != 200) {
            onIssue(ghcnhHttpIssue(GhcnhDiagnosticStage.YEAR_DOWNLOAD, response.statusCode))
            return null
        }

        return parseYear(stationId, year, startInclusive, endExclusive) {
            decodeObservationUtf8(response.body).lineSequence()
        }
    }

    private fun parseYear(
        stationId: String,
        year: Int,
        startInclusive: Instant,
        endExclusive: Instant,
        lines: () -> Sequence<String>,
    ): List<GhcnhRawObservation>? = try {
        GhcnhObservationParser.parseLines(
            lines = lines(),
            expectedStationId = stationId,
            expectedYear = year,
            retain = { !it.isBefore(startInclusive) && it.isBefore(endExclusive) },
        )
    } catch (failure: GhcnhRangeFailure) {
        onIssue(failure.issue)
        null
    } catch (_: IllegalArgumentException) {
        onIssue(GhcnhDiagnosticIssue(GhcnhDiagnosticStage.YEAR_PARSE, GhcnhDiagnosticReason.INVALID_DATA))
        null
    } catch (_: CharacterCodingException) {
        onIssue(GhcnhDiagnosticIssue(GhcnhDiagnosticStage.YEAR_PARSE, GhcnhDiagnosticReason.INVALID_DATA))
        null
    }

    companion object {
        // Used by the Android repository's production verification composition.
        @Suppress("unused")
        fun default(onIssue: (GhcnhDiagnosticIssue) -> Unit = {}): GhcnhObservationSource =
            GhcnhObservationSource(DefaultBoundedHttpsTransport(), onIssue = onIssue)
    }
}

private fun requestedYears(
    startInclusive: Instant,
    endExclusive: Instant,
): IntRange {
    val first = startInclusive.atOffset(ZoneOffset.UTC).year
    val lastIncluded = endExclusive.minusNanos(1)
    val last = lastIncluded.atOffset(ZoneOffset.UTC).year
    return first..last
}

internal fun decodeObservationUtf8(bytes: ByteArray): String =
    StandardCharsets.UTF_8
        .newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes))
        .toString()
