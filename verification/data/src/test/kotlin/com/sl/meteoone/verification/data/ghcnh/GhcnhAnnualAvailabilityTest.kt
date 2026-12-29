package com.sl.meteoone.verification.data.ghcnh

import com.sl.meteoone.core.model.ForecastCoordinate
import com.sl.meteoone.core.network.BoundedHttpsCall
import com.sl.meteoone.core.network.BoundedHttpsRequest
import com.sl.meteoone.core.network.BoundedHttpsResponse
import com.sl.meteoone.core.network.BoundedHttpsResult
import com.sl.meteoone.core.network.BoundedHttpsTransport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class GhcnhAnnualAvailabilityTest {
    @Test
    fun preservesSplitStationKeyInsideListing() {
        val id = "RSM00000001"
        val body = listing("RSM", 2026, listOf(id), false).decodeToString()
            .replace(id, "RSM<![CDATA[0000]]>0001")
        assertEquals(setOf(id), parseAnnualListing(body.encodeToByteArray(), "RSM", 2026).stationIds)
    }

    @Test
    fun completeListingsPrioritizeActualFilesOutsideInitialNearestPool() {
        val stations = (1..25).map { i ->
            station("RSM${i.toString().padStart(8, '0')}", 0.001 * i)
        }
        val ranker = GhcnhStationCandidateRanker(maxCandidates = 20)
        val eligible = ranker.rankAll(ForecastCoordinate(0.0, 0.0), null, stations)
        val requests = mutableListOf<BoundedHttpsRequest>()
        val active = stations.last().stationId
        val transport = transport(requests) { _ -> listing("RSM", 2026, listOf(active), false) }
        val ranked = GhcnhAnnualAvailability(transport) { error("Unexpected issue") }.prioritize(eligible, 2026..2026)
        assertEquals(active, ranked.first().station.stationId)
        assertEquals(25, ranked.size)
        assertEquals(1, requests.size)
        assertEquals("noaa-ghcnh-pds.s3.amazonaws.com", requests.single().uri.host)
        assertEquals("list-type=2&prefix=hourly/access/by-year/2026/psv/GHCNh_RSM&max-keys=1000", requests.single().uri.rawQuery)
        assertEquals(512L * 1024, requests.single().maxResponseBytes)
    }

    @Test
    fun incompleteOrFailedListingsNeverProveAbsenceAndRequestsAreBounded() {
        val ranked = listOf("USA", "USB", "USC", "USD", "USE", "USF", "USG", "USH", "USI").mapIndexed { i, prefix ->
            GhcnhStationCandidate(station(prefix + "00000001", i * 0.01), i.toDouble(), null)
        }
        val requests = mutableListOf<BoundedHttpsRequest>()
        val transport = transport(requests) { request ->
            val prefix = request.uri.rawQuery.substringAfter("GHCNh_").substringBefore("&")
            listing(prefix, 2026, emptyList(), true)
        }
        assertEquals(ranked, GhcnhAnnualAvailability(transport) { error("Unexpected issue") }.prioritize(ranked, 2025..2026))
        assertEquals(8, requests.size)
        val partial = parseAnnualListing(listing("USA", 2026, listOf("USA00000001"), true), "USA", 2026)
        assertTrue(partial.truncated)
        assertEquals(setOf("USA00000001"), partial.stationIds)
    }

    @Test
    fun rejectsUnsafeXmlAndMismatchedOrDuplicateKeys() {
        val valid = listing("RSM", 2026, listOf("RSM00000001"), false)
        val bad = listOf(
            valid.decodeToString().replace("RSM00000001", "USW00000001"),
            valid.decodeToString().replace("2026.psv", "2025.psv"),
            valid.decodeToString().replace("<KeyCount>1", "<KeyCount>2"),
            listing("RSM", 2026, listOf("RSM00000001", "RSM00000001"), false).decodeToString(),
            "<!DOCTYPE x [<!ENTITY file SYSTEM \"file:///etc/passwd\">]>" + valid.decodeToString(),
        )
        bad.forEach { assertFailsWith<IllegalArgumentException> { parseAnnualListing(it.encodeToByteArray(), "RSM", 2026) } }
    }

    private fun station(id: String, lat: Double) = GhcnhStationMetadata(
        id, lat, 0.0, 5.0, null, id, false, null, null, null,
    )

    private fun transport(
        requests: MutableList<BoundedHttpsRequest>,
        response: (BoundedHttpsRequest) -> ByteArray,
    ) = BoundedHttpsTransport { request ->
        requests += request
        object : BoundedHttpsCall {
            override fun execute(): BoundedHttpsResult =
                BoundedHttpsResult.Success(BoundedHttpsResponse(200, emptyMap(), response(request)))
            override fun cancel() = Unit
        }
    }

    private fun listing(prefix: String, year: Int, ids: List<String>, truncated: Boolean): ByteArray =
        ("<ListBucketResult xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">" +
            "<Name>noaa-ghcnh-pds</Name><Prefix>hourly/access/by-year/$year/psv/GHCNh_$prefix</Prefix>" +
            "<KeyCount>${ids.size}</KeyCount><IsTruncated>$truncated</IsTruncated>" +
            ids.joinToString("") { "<Contents><Key>hourly/access/by-year/$year/psv/GHCNh_${it}_$year.psv</Key></Contents>" } +
            "</ListBucketResult>").encodeToByteArray()
}
