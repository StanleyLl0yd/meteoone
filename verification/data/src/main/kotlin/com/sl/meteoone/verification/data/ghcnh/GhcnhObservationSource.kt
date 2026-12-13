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

internal const val GHCNH_CANDIDATE_POOL_SIZE = 20
private const val MAX_OBSERVATION_CANDIDATES = 5
private const val MAX_MISSING_YEARS = 256
private val MISSING_YEAR_TTL: Duration = Duration.ofHours(1)
private val MAX_OBSERVATION_WINDOW: Duration = Duration.ofDays(180)

class GhcnhObservationSource internal constructor(
    private val transport: BoundedHttpsTransport,
    private val onIssue: (GhcnhDiagnosticIssue) -> Unit = {},
    private val endpoints: List<GhcnhEndpoint> = listOf(GhcnhEndpoint.NCEI),
    private val now: () -> Instant = Instant::now,
) {
    init {
        require(endpoints.isNotEmpty() && endpoints.size == endpoints.distinct().size)
    }

    private val missingYears = linkedMapOf<Pair<String, Int>, Instant>()
    private val unsuccessfulCandidates = linkedMapOf<Pair<String, IntRange>, Instant>()

    @Synchronized
    private fun retryOrder(
        candidates: List<GhcnhStationCandidate>,
        years: IntRange,
        at: Instant,
    ): List<GhcnhStationCandidate> {
        unsuccessfulCandidates.entries.removeAll { (_, triedAt) ->
            at.isBefore(triedAt) || !at.isBefore(triedAt.plus(MISSING_YEAR_TTL))
        }
        return candidates.sortedWith(
            compareBy<GhcnhStationCandidate> { unsuccessfulCandidates[it.station.stationId to years] != null }
                .thenBy { unsuccessfulCandidates[it.station.stationId to years] },
        )
    }

    @Synchronized
    private fun rememberUnsuccessful(stationId: String, years: IntRange) {
        val key = stationId to years
        unsuccessfulCandidates.remove(key)
        if (unsuccessfulCandidates.size >= MAX_MISSING_YEARS) {
            unsuccessfulCandidates.remove(unsuccessfulCandidates.keys.first())
        }
        unsuccessfulCandidates[key] = now()
    }

    @Synchronized
    private fun forgetUnsuccessful(stationId: String, years: IntRange) {
        unsuccessfulCandidates.remove(stationId to years)
    }

    @Synchronized
    private fun recentlyMissing(stationId: String, year: Int, at: Instant): Boolean {
        val key = stationId to year
        val recorded = missingYears[key] ?: return false
        if (!at.isBefore(recorded) && at.isBefore(recorded.plus(MISSING_YEAR_TTL))) return true
        missingYears.remove(key)
        return false
    }

    @Synchronized
    private fun rememberMissing(stationId: String, year: Int) {
        val key = stationId to year
        missingYears.remove(key)
        if (missingYears.size >= MAX_MISSING_YEARS) missingYears.remove(missingYears.keys.first())
        missingYears[key] = now()
    }

    fun observations(
        candidates: List<GhcnhStationCandidate>,
        startInclusive: Instant,
        endExclusive: Instant,
    ): GhcnhObservationsResult {
        require(candidates.size <= GHCNH_CANDIDATE_POOL_SIZE) {
            "GHCNh observation candidate pool exceeds the production fallback bound"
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
        val current = now()
        var attempted = 0
        for (candidate in retryOrder(candidates, years, current)) {
            if (attempted >= MAX_OBSERVATION_CANDIDATES) break
            val pendingYears = years.filterNot { year ->
                recentlyMissing(candidate.station.stationId, year, current).also { missing ->
                    if (missing) onIssue(GhcnhDiagnosticIssue(
                        GhcnhDiagnosticStage.YEAR_DOWNLOAD, GhcnhDiagnosticReason.RECENTLY_MISSING,
                    ))
                }
            }
            if (pendingYears.isEmpty()) continue
            attempted += 1
            val raw = ArrayList<GhcnhRawObservation>()
            var parsedYear = false
            pendingYears.forEach { year ->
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
                forgetUnsuccessful(candidate.station.stationId, years)
                return GhcnhObservationsResult.Available(series)
            }
            if (parsedYear) {
                onIssue(GhcnhDiagnosticIssue(GhcnhDiagnosticStage.NORMALIZATION, GhcnhDiagnosticReason.NO_USABLE_OBSERVATIONS))
            }
            // A failed attempt changes retry order, not observation eligibility.
            val checkedAt = now()
            if (pendingYears.any { !recentlyMissing(candidate.station.stationId, it, checkedAt) }) {
                rememberUnsuccessful(candidate.station.stationId, years)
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
        for (endpoint in endpoints) {
            val request = GhcnhObservationRequestPlanner.plan(stationId, year, endpoint)
            when (val result = fetchYearFrom(request, startInclusive, endExclusive)) {
                is YearResult.Available -> return result.rows
                is YearResult.Unavailable -> {
                    val issue = result.issue
                    onIssue(issue.copy(endpoint = endpoint))
                    if (endpoint == endpoints.first() &&
                        issue.stage == GhcnhDiagnosticStage.YEAR_DOWNLOAD && issue.httpStatus == 404
                    ) {
                        rememberMissing(stationId, year)
                    }
                    if (issue.stage != GhcnhDiagnosticStage.YEAR_DOWNLOAD || !issue.canFailOver()) break
                }
            }
        }
        return null
    }

    private sealed interface YearResult {
        data class Available(val rows: List<GhcnhRawObservation>) : YearResult
        data class Unavailable(val issue: GhcnhDiagnosticIssue) : YearResult
    }

    private fun fetchYearFrom(
        request: GhcnhObservationRequest,
        startInclusive: Instant,
        endExclusive: Instant,
    ): YearResult {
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
                    return parseYear(request.stationId, request.year, startInclusive, endExclusive) {
                        GhcnhRangeReader(transport).lines(request)
                    }
                }
                return YearResult.Unavailable(result.toGhcnhIssue(GhcnhDiagnosticStage.YEAR_DOWNLOAD))
            }
            is BoundedHttpsResult.Success -> result.response
        }
        if (response.statusCode != 200) {
            return YearResult.Unavailable(ghcnhHttpIssue(GhcnhDiagnosticStage.YEAR_DOWNLOAD, response.statusCode))
        }

        return parseYear(request.stationId, request.year, startInclusive, endExclusive) {
            decodeObservationUtf8(response.body).lineSequence()
        }
    }

    private fun parseYear(
        stationId: String,
        year: Int,
        startInclusive: Instant,
        endExclusive: Instant,
        lines: () -> Sequence<String>,
    ): YearResult = try {
        YearResult.Available(GhcnhObservationParser.parseLines(
            lines = lines(),
            expectedStationId = stationId,
            expectedYear = year,
            retain = { !it.isBefore(startInclusive) && it.isBefore(endExclusive) },
        ))
    } catch (failure: GhcnhRangeFailure) {
        YearResult.Unavailable(failure.issue)
    } catch (_: IllegalArgumentException) {
        YearResult.Unavailable(GhcnhDiagnosticIssue(GhcnhDiagnosticStage.YEAR_PARSE, GhcnhDiagnosticReason.INVALID_DATA))
    } catch (_: CharacterCodingException) {
        YearResult.Unavailable(GhcnhDiagnosticIssue(GhcnhDiagnosticStage.YEAR_PARSE, GhcnhDiagnosticReason.INVALID_DATA))
    }

    companion object {
        // Used by the Android repository's production verification composition.
        @Suppress("unused")
        fun default(onIssue: (GhcnhDiagnosticIssue) -> Unit = {}): GhcnhObservationSource =
            GhcnhObservationSource(DefaultBoundedHttpsTransport(), onIssue = onIssue, endpoints = GHCNH_PRODUCTION_ENDPOINTS)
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
