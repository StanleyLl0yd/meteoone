package com.sl.meteoone.verification.data.wis2

import com.sl.meteoone.core.model.ForecastCoordinate
import com.sl.meteoone.core.network.BoundedHttpsCall
import com.sl.meteoone.core.network.BoundedHttpsRequest
import com.sl.meteoone.core.network.BoundedHttpsResponse
import com.sl.meteoone.core.network.BoundedHttpsResult
import com.sl.meteoone.core.network.BoundedHttpsTransport
import java.time.Instant
import java.time.LocalDate
import java.time.Duration
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class Wis2SurfaceEvidenceTest {
    private val header = "centre\twmo_id\tlatitude\tlongitude\televation_m\n"
    private val row = "ru-roshydromet\t26063\t59.9667\t30.3\t6.0\n"
    private val catalogue = Wis2StationCatalog.parse(header + row)
    private val entry = catalogue.entries.single()
    private val time = Instant.parse("2026-12-15T15:00:00Z")
    private val start = time.minus(Duration.ofHours(1))
    private val end = time.plus(Duration.ofHours(1))
    private val report = Wis2DecodedSurface("26063", time, 59.9667, 30.3, 6.0,
        268.05, 101380.0, 1.0, 50.0)

    @Test
    fun bundledCatalogRetainsAllVerifiedStationRows() {
        val entries = Wis2StationCatalog.bundled().entries
        assertEquals(962, entries.size)
        assertEquals(860, entries.count { it.ref.centre == Wis2SynopCentre.ROSHYDROMET })
        assertEquals(28, entries.count { it.ref.centre == Wis2SynopCentre.BELGIDROMET })
        assertEquals(74, entries.count { it.ref.centre == Wis2SynopCentre.IRIMO })
        assertTrue(entries.any { it.ref.centre == Wis2SynopCentre.ROSHYDROMET && it.ref.wmoId == "26063" })
    }

    @Test
    fun catalogUsesStrictPublicIdentityAndGeometry() {
        assertEquals("wmo-wis2-synop:ru-roshydromet", entry.station.sourceId)
        assertEquals("0-20000-0-26063", entry.station.stationId)
        for (bad in listOf(row + row, row.replace("26063", "2606/"), row.replace("59.9667", "NaN"),
            row.replace("6.0\n", "9999\n"), row.replace("ru-roshydromet", "other"))) {
            assertFailsWith<IllegalArgumentException> { Wis2StationCatalog.parse(header + bad) }
        }
    }

    @Test
    fun verifiedReportConvertsUnitsAndPreservesSource() {
        val observation = assertNotNull(Wis2SurfaceAdmission.resolve(entry, time, listOf(report), start, end))
        assertEquals(entry.station, observation.station)
        assertEquals(time, observation.observedAt)
        assertEquals(-5.1, assertNotNull(observation.temperatureC), 1e-8)
        assertEquals(1013.8, assertNotNull(observation.pressureSeaLevelHpa), 1e-8)
        assertEquals(1.0, observation.windSpeedMps)
        assertEquals(50.0, observation.windDirectionDegrees)
    }

    @Test
    fun rejectsWrongIdentityGeometryTimeAndFutureReports() {
        for (bad in listOf(report.copy(wmoId = "27612"), report.copy(latitude = 60.0),
            report.copy(elevationMeters = null), report.copy(observedAt = time.plusSeconds(60)))) {
            assertNull(Wis2SurfaceAdmission.resolve(entry, time, listOf(bad), start, end))
        }
        assertNull(Wis2SurfaceAdmission.resolve(entry, time, listOf(report), start, time))
    }

    @Test
    fun conflictingRevisionsAndInvalidFieldsNeverBecomeTruth() {
        val conflicting = report.copy(temperatureKelvin = 269.05, windDirectionDegrees = 60.0)
        val result = assertNotNull(Wis2SurfaceAdmission.resolve(entry, time, listOf(report, conflicting), start, end))
        assertNull(result.temperatureC)
        assertNull(result.windSpeedMps)
        assertNull(result.windDirectionDegrees)
        assertEquals(1013.8, assertNotNull(result.pressureSeaLevelHpa), 1e-8)
        val invalid = report.copy(temperatureKelvin = 999.0, pressureSeaLevelPa = Double.NaN, windSpeedMps = -1.0)
        assertNull(Wis2SurfaceAdmission.resolve(entry, time, listOf(invalid), start, end))
        val calm = assertNotNull(Wis2SurfaceAdmission.resolve(entry, time,
            listOf(report.copy(windSpeedMps = 0.0, windDirectionDegrees = null)), start, end))
        assertEquals(0.0, calm.windSpeedMps)
        assertNull(calm.windDirectionDegrees)
    }

    @Test
    fun acquirerRequiresCompleteRevisionGroupAndSkipsArchivedTimes() {
        val day = LocalDate.parse("2026-12-15")
        val key = entry.ref.objectKey(time)
        val revision = entry.ref.objectKey(time, "-1797348184.0")
        val body = byteArrayOf(66, 85, 70, 82, 0, 0, 12, 4, 55, 55, 55, 55)
        var failRevision = true
        val requests = mutableListOf<BoundedHttpsRequest>()
        val transport = BoundedHttpsTransport { request ->
            requests += request
            object : BoundedHttpsCall {
                override fun execute(): BoundedHttpsResult {
                    val response = if (request.uri.rawQuery != null) {
                        val xml = "<ListBucketResult xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">" +
                            "<Prefix>${entry.ref.dayPrefix(day)}</Prefix><KeyCount>2</KeyCount><IsTruncated>false</IsTruncated>" +
                            listOf(key, revision).joinToString("") { "<Contents><Key>$it</Key><Size>12</Size></Contents>" } +
                            "</ListBucketResult>"
                        BoundedHttpsResponse(200, emptyMap(), xml.encodeToByteArray())
                    } else if (failRevision && request.uri.rawPath == "/$revision") {
                        BoundedHttpsResponse(404, emptyMap(), byteArrayOf())
                    } else BoundedHttpsResponse(200, emptyMap(), body)
                    return BoundedHttpsResult.Success(response)
                }
                override fun cancel() = Unit
            }
        }
        val acquirer = Wis2SurfaceAcquirer(Wis2SynopSource(transport), Wis2SurfaceDecoder { report }, { 0L })
        val target = ForecastCoordinate(60.0, 30.3)
        assertNull(acquirer.acquire(catalogue, target, 6, start, end))
        assertEquals(3, requests.size)
        failRevision = false
        requests.clear()
        assertEquals(1, assertNotNull(acquirer.acquire(catalogue, target, 6, start, end)).observations.size)
        assertEquals(3, requests.size)
        requests.clear()
        assertTrue(assertNotNull(acquirer.acquire(catalogue, target, 6, start, end,
            mapOf(entry.station to setOf(time)))).observations.isEmpty())
        assertEquals(1, requests.size)
        requests.clear()
        assertNull(acquirer.acquire(catalogue, ForecastCoordinate(0.0, 0.0), 6, start, end))
        assertTrue(requests.isEmpty())
    }
}
