package com.sl.meteoone.verification.data.ghcnh

import com.sl.meteoone.core.model.ForecastCoordinate
import java.io.File
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import org.junit.Assume.assumeTrue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class GhcnhProspectivePilotTest {
    private data class Grid(val station: String, val coordinate: ForecastCoordinate)

    private val grids = linkedMapOf(
        "berlin_public" to Grid("GMI0000EDDI", ForecastCoordinate(52.5, 13.4)),
        "reykjavik_public" to Grid("ICM00004838", ForecastCoordinate(64.1, -21.9)),
    )

    @Test
    fun normalizePinnedPublicEvidence() {
        val root = System.getenv("METEOONE_PROSPECTIVE_TRUTH_DIR")
        assumeTrue(root != null)
        val directory = File(requireNotNull(root))
        require(directory.isDirectory)
        val truth = File(directory, "truth.tsv")
        val coverage = File(directory, "coverage.tsv")
        require(!truth.exists() && !coverage.exists())
        val catalog = GhcnhStationListParser.parse(read(directory, "ghcnh-station-list.txt", 8L * 1024 * 1024))
        val plans = read(directory, "windows.tsv", 4096).lineSequence()
            .filter { it.isNotBlank() }.map { it.split('\t') }.toList()
        require(plans.map { it.first() } == grids.keys.toList())
        val truthRows = mutableListOf(TRUTH_HEADER)
        val coverageRows = mutableListOf(COVERAGE_HEADER)
        for (plan in plans) {
            require(plan.size == 4)
            val (id, stationId, startText, endText) = plan
            val grid = grids.getValue(id)
            require(stationId == grid.station)
            val start = Instant.parse(startText)
            val end = Instant.parse(endText)
            require(start.isBefore(end) && Duration.between(start, end) <= Duration.ofDays(4))
            require(start.atOffset(ZoneOffset.UTC).year == 2026 && end.atOffset(ZoneOffset.UTC).year == 2026)
            val candidate = GhcnhStationCandidateRanker().rank(
                grid.coordinate, null, catalog.filter { it.stationId == stationId },
            ).single()
            val payload = read(directory, "GHCNh_${stationId}_2026.psv", 32L * 1024 * 1024)
            val normalized = normalize(candidate, payload, start, end)
            truthRows += rows(id, stationId, normalized.series)
            coverageRows += listOf(
                id, stationId, candidate.distanceKm, normalized.latestRaw, normalized.series.evidence.size,
                normalized.series.surfaceObservations.size, normalized.series.precipitationObservations.size,
            ).joinToString("\t") { it?.toString().orEmpty() }
        }
        check(truth.createNewFile())
        truth.writeText(truthRows.joinToString("\n", postfix = "\n"))
        check(coverage.createNewFile())
        coverage.writeText(coverageRows.joinToString("\n", postfix = "\n"))
    }

    private data class Normalized(val series: GhcnhObservationSeries, val latestRaw: Instant?)

    private fun normalize(
        candidate: GhcnhStationCandidate, payload: String, start: Instant, end: Instant,
    ): Normalized {
        var latest: Instant? = null
        val raw = GhcnhObservationParser.parseLines(payload.lineSequence(), candidate.station.stationId, 2026) {
            if (latest?.let { previous -> it.isAfter(previous) } != false) latest = it
            !it.isBefore(start) && it.isBefore(end)
        }
        val series = GhcnhObservationNormalizer.normalize(candidate, raw, start, end)
        return Normalized(series, latest)
    }

    private fun rows(id: String, station: String, series: GhcnhObservationSeries): List<String> = buildList {
        series.surfaceObservations.forEach {
            add(listOf(id, station, "surface", null, it.observedAt, it.temperatureC,
                it.pressureSeaLevelHpa, it.windSpeedMps, it.windDirectionDegrees, null)
                .joinToString("\t") { value -> value?.toString().orEmpty() })
        }
        series.precipitationObservations.forEach {
            add(listOf(id, station, "precipitation", it.interval.start, it.interval.end,
                null, null, null, null, it.amountMm)
                .joinToString("\t") { value -> value?.toString().orEmpty() })
        }
    }

    private fun read(directory: File, name: String, limit: Long): String {
        val file = File(directory, name)
        require(file.isFile && file.length() in 1..limit)
        return decodeObservationUtf8(file.readBytes())
    }

    @Test
    fun normalizationBridgePreservesQcAndExactIntervals() {
        val station = GhcnhStationMetadata(
            "GMI0000EDDI", 52.5, 13.4, 30.0, null, "PUBLIC TEST", false, null, null, null,
        )
        val candidate = GhcnhStationCandidate(station, 0.0, null)
        val start = Instant.parse("2026-12-10T09:00:00Z")
        val end = Instant.parse("2026-12-10T12:00:00Z")
        val columns = listOf("Station_ID", "DATE", "LATITUDE", "LONGITUDE", "ELEVATION") +
            listOf("temperature", "precipitation_3_hour").flatMap { v ->
                listOf(v, "${v}_measurement_code", "${v}_quality_code", "${v}_report_type",
                    "${v}_source_code", "${v}_source_station_id")
            }
        fun line(time: String, t: String, quality: String, p: String, measurement: String): String =
            listOf(station.stationId, time, "52.5", "13.4", "30",
                t, "", quality, "TEST", "1", station.stationId,
                p, measurement, "5", "TEST", "1", station.stationId).joinToString("|")
        val payload = listOf(columns.joinToString("|"),
            line("2026-12-10T10:00:00Z", "8", "5", "2", ""),
            line("2026-12-10T11:00:00Z", "99", "2", "0", "T"),
            line("2026-12-11T00:00:00Z", "9", "5", "0", "")).joinToString("\n")
        val normalized = normalize(candidate, payload, start, end)
        assertEquals(Instant.parse("2026-12-11T00:00:00Z"), normalized.latestRaw)
        assertEquals(1, normalized.series.surfaceObservations.size)
        assertEquals(1, normalized.series.precipitationObservations.size)
        assertEquals(8.0, normalized.series.surfaceObservations.single().temperatureC)
        assertEquals(Instant.parse("2026-12-10T07:00:00Z"),
            normalized.series.precipitationObservations.single().interval.start)
        assertEquals(2, rows("berlin_public", station.stationId, normalized.series).size)
        assertFailsWith<IllegalArgumentException> {
            normalize(candidate, payload.replace("GMI0000EDDI", "GMI0000EDDB"), start, end)
        }
    }

    private companion object {
        const val TRUTH_HEADER = "grid\tstation_id\tkind\tstart_at\tend_at\ttemperature_c\tpressure_hpa\twind_speed_mps\twind_direction_degrees\tprecipitation_mm"
        const val COVERAGE_HEADER = "grid\tstation_id\tdistance_km\tlatest_raw_at\tretained_raw\tsurface_count\tprecipitation_count"
    }
}
