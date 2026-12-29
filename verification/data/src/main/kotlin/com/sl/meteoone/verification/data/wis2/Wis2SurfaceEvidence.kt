package com.sl.meteoone.verification.data.wis2

import com.sl.meteoone.core.model.ForecastCoordinate
import com.sl.meteoone.core.network.DefaultBoundedHttpsTransport
import com.sl.meteoone.verification.data.ghcnh.GhcnhStationCandidateRanker
import com.sl.meteoone.verification.domain.ObservationStation
import com.sl.meteoone.verification.domain.SurfaceObservation
import java.security.MessageDigest
import java.io.ByteArrayOutputStream
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

private const val MAX_CATALOG_CHARS = 128 * 1024
private const val MAX_CATALOG_STATIONS = 1200
private const val MAX_CANDIDATES = 3
private const val MAX_OBJECT_REQUESTS = 32
private const val MAX_REVISIONS_PER_TIME = 4
private val CACHE_WINDOW = Duration.ofHours(24)
private val ACQUISITION_BUDGET = Duration.ofSeconds(45)

// Used by the Android M4VerificationEvidenceCoordinator.
@Suppress("unused")
val WIS2_SURFACE_SOURCE_IDS: Set<String> = Wis2SynopCentre.entries.map { "wmo-wis2-synop:${it.path}" }.toSet()

internal data class Wis2CatalogEntry(
    val ref: Wis2SynopStation,
    val station: ObservationStation,
)

class Wis2StationCatalog private constructor(internal val entries: List<Wis2CatalogEntry>) {
    companion object {
        private const val BUNDLED_SHA256 = "94f52b4c97c57d7869a817113d1e91948c491bd0ddc33c492938b3f35c6f31d6"

        fun bundled(): Wis2StationCatalog {
            val stream = requireNotNull(Wis2StationCatalog::class.java.getResourceAsStream("/wis2/stations.tsv"))
            val bytes = stream.use { input ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(4096)
                var total = 0
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    require(count <= MAX_CATALOG_CHARS - total)
                    output.write(buffer, 0, count)
                    total += count
                }
                output.toByteArray()
            }
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
                "%02x".format(it.toInt() and 0xff)
            }
            require(digest == BUNDLED_SHA256)
            return parse(bytes.decodeToString(throwOnInvalidSequence = true))
        }

        fun parse(tsv: String): Wis2StationCatalog {
            require(tsv.length <= MAX_CATALOG_CHARS)
            val lines = tsv.lineSequence().map { it.removeSuffix("\r") }.iterator()
            require(lines.hasNext() && lines.next() == "centre\twmo_id\tlatitude\tlongitude\televation_m")
            val entries = ArrayList<Wis2CatalogEntry>()
            val seen = HashSet<Wis2SynopStation>()
            while (lines.hasNext()) {
                val line = lines.next()
                if (line.isEmpty() && !lines.hasNext()) break
                require(entries.size < MAX_CATALOG_STATIONS)
                val fields = line.split('\t')
                require(fields.size == 5)
                val centre = Wis2SynopCentre.entries.singleOrNull { it.path == fields[0] }
                requireNotNull(centre)
                val ref = Wis2SynopStation(centre, fields[1])
                require(seen.add(ref))
                val elevation = fields[4].takeIf(String::isNotEmpty)?.toDouble()
                require(elevation == null || elevation.isFinite() && elevation in -500.0..9000.0)
                val station = ObservationStation(
                    sourceId = "wmo-wis2-synop:${centre.path}",
                    stationId = ref.wigosId,
                    latitude = fields[2].toDouble(),
                    longitude = fields[3].toDouble(),
                    elevationMeters = elevation,
                )
                entries += Wis2CatalogEntry(ref, station)
            }
            require(entries.isNotEmpty())
            return Wis2StationCatalog(entries.sortedWith(compareBy({ it.ref.centre.path }, { it.ref.wmoId })))
        }
    }
}

/** A decoded report with original BUFR units. Admission remains in this module. */
data class Wis2DecodedSurface(
    val wmoId: String,
    val observedAt: Instant,
    val latitude: Double,
    val longitude: Double,
    val elevationMeters: Double?,
    val temperatureKelvin: Double?,
    val pressureSeaLevelPa: Double?,
    val windSpeedMps: Double?,
    val windDirectionDegrees: Double?,
)

fun interface Wis2SurfaceDecoder {
    /** Returns null for a rejected or unsupported message. Cancellation must propagate. */
    fun decode(payload: ByteArray): Wis2DecodedSurface?
}

data class Wis2SurfaceSeries(
    val station: ObservationStation,
    val observations: List<SurfaceObservation>,
)

internal object Wis2SurfaceAdmission {
    fun resolve(
        entry: Wis2CatalogEntry,
        namedTime: Instant,
        reports: List<Wis2DecodedSurface>,
        startInclusive: Instant,
        endExclusive: Instant,
    ): SurfaceObservation? {
        require(startInclusive.isBefore(endExclusive))
        if (reports.isEmpty() || reports.size > MAX_REVISIONS_PER_TIME ||
            namedTime.isBefore(startInclusive) || !namedTime.isBefore(endExclusive)
        ) return null
        // Station metadata comes from verified public SYNOP. Do not silently relocate it.
        if (reports.any {
                it.wmoId != entry.ref.wmoId || it.observedAt != namedTime ||
                    it.latitude != entry.station.latitude || it.longitude != entry.station.longitude ||
                    it.elevationMeters != entry.station.elevationMeters
            }
        ) return null

        fun unique(selector: (Wis2DecodedSurface) -> Double?): Double? =
            reports.mapNotNull(selector).distinct().singleOrNull()

        // Preserve the established M0 WIS2 physical ranges. Missing or conflicting values
        // are not evidence. The fixed template carries no explicit per-field QC flag.
        val temperature = unique {
            it.temperatureKelvin?.minus(273.15)?.takeIf { value -> value in -90.0..60.0 }
        }
        val pressure = unique {
            it.pressureSeaLevelPa?.div(100.0)?.takeIf { value -> value in 800.0..1100.0 }
        }
        val speed = unique { it.windSpeedMps?.takeIf { value -> value in 0.0..100.0 } }
        val direction = unique {
            it.windDirectionDegrees?.takeIf { value -> value in 0.0..360.0 }
                ?.let { value -> if (value == 360.0) 0.0 else value }
        }.takeUnless { speed == 0.0 }
        val usableWind = speed != null && (speed == 0.0 || direction != null)
        if (temperature == null && pressure == null && !usableWind) return null
        return SurfaceObservation(
            station = entry.station,
            observedAt = namedTime,
            temperatureC = temperature,
            pressureSeaLevelHpa = pressure,
            windSpeedMps = speed.takeIf { usableWind },
            windDirectionDegrees = direction.takeIf { usableWind },
        )
    }
}

/** Bounded, synchronous catch-up only. The caller owns its IO context and cancellation. */
class Wis2SurfaceAcquirer internal constructor(
    private val source: Wis2SynopSource,
    private val decoder: Wis2SurfaceDecoder,
    private val monotonicNanos: () -> Long = System::nanoTime,
) {
    private val ranker = GhcnhStationCandidateRanker(maxCandidates = MAX_CANDIDATES)

    fun acquire(
        catalog: Wis2StationCatalog,
        target: ForecastCoordinate,
        targetElevationMeters: Int?,
        startInclusive: Instant,
        endExclusive: Instant,
        alreadyStored: Map<ObservationStation, Set<Instant>> = emptyMap(),
        checkCancelled: () -> Unit = {},
    ): Wis2SurfaceSeries? {
        require(startInclusive.isBefore(endExclusive))
        val windowStart = maxOf(startInclusive, endExclusive.minus(CACHE_WINDOW))
        val firstDay = windowStart.atOffset(ZoneOffset.UTC).toLocalDate()
        val lastDay = endExclusive.minusNanos(1).atOffset(ZoneOffset.UTC).toLocalDate()
        val days = listOf(firstDay, lastDay).distinct()
        val started = monotonicNanos()
        var objectRequests = 0

        fun budgetAvailable(): Boolean {
            checkCancelled()
            val elapsed = monotonicNanos() - started
            return elapsed >= 0 && elapsed < ACQUISITION_BUDGET.toNanos() &&
                objectRequests < MAX_OBJECT_REQUESTS
        }

        val ranked = ranker.rankStoredStations(target, targetElevationMeters, catalog.entries.map { it.station })
        for (station in ranked) {
            if (!budgetAvailable()) break
            val entry = catalog.entries.single { it.station == station }
            val stored = alreadyStored[station].orEmpty()
            val available = ArrayList<Wis2SynopObject>()
            for (day in days) {
                if (!budgetAvailable()) break
                when (val listing = source.listDay(entry.ref, day)) {
                    is Wis2ReadResult.Available -> available += listing.value
                    is Wis2ReadResult.Unavailable -> Unit
                }
            }

            val observations = ArrayList<SurfaceObservation>()
            val groups = available
                .filter { !it.namedTime.isBefore(windowStart) && it.namedTime.isBefore(endExclusive) && it.namedTime !in stored }
                .groupBy(Wis2SynopObject::namedTime)
                .toSortedMap(reverseOrder())
            for ((time, variants) in groups) {
                if (!budgetAvailable()) break
                if (variants.size > MAX_REVISIONS_PER_TIME || variants.size > MAX_OBJECT_REQUESTS - objectRequests) continue
                val decoded = ArrayList<Wis2DecodedSurface>(variants.size)
                for (variant in variants) {
                    if (!budgetAvailable()) break
                    objectRequests++
                    val payload = when (val result = source.fetch(variant)) {
                        is Wis2ReadResult.Available -> result.value
                        is Wis2ReadResult.Unavailable -> break
                    }
                    checkCancelled()
                    val report = decoder.decode(payload) ?: break
                    decoded += report
                }
                checkCancelled()
                // Never admit a subset of a revision group when another listed object failed.
                if (decoded.size != variants.size) continue
                Wis2SurfaceAdmission.resolve(entry, time, decoded, windowStart, endExclusive)?.let(observations::add)
            }
            if (observations.isNotEmpty()) {
                return Wis2SurfaceSeries(station, observations.sortedBy(SurfaceObservation::observedAt))
            }
            // Keep the selected stored series when there is no new observation; do not jump
            // to a less representative station solely because the latest report is unchanged.
            if (stored.any { !it.isBefore(windowStart) && it.isBefore(endExclusive) }) {
                return Wis2SurfaceSeries(station, emptyList())
            }
        }
        return null
    }

    companion object {
        @Suppress("unused") // Android coordinator factory
        fun default(decoder: Wis2SurfaceDecoder): Wis2SurfaceAcquirer =
            Wis2SurfaceAcquirer(Wis2SynopSource(DefaultBoundedHttpsTransport()), decoder)
    }
}
