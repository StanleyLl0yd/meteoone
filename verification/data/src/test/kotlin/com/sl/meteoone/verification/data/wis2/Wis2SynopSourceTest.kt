package com.sl.meteoone.verification.data.wis2

import com.sl.meteoone.core.network.BoundedHttpsCall
import com.sl.meteoone.core.network.BoundedHttpsRequest
import com.sl.meteoone.core.network.BoundedHttpsResponse
import com.sl.meteoone.core.network.BoundedHttpsResult
import com.sl.meteoone.core.network.BoundedHttpsTransport
import java.time.Instant
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class Wis2SynopSourceTest {
    private val station = Wis2SynopStation(Wis2SynopCentre.ROSHYDROMET, "26063")
    private val day = LocalDate.parse("2026-12-14")
    private val stamp = Instant.parse("2026-12-14T15:00:00Z")
    private val key = station.objectKey(stamp)

    @Test
    fun preservesSplitObjectKeyInsideListing() {
        val split = key.take(3) + "<![CDATA[" + key.substring(3, 8) + "]]>" + key.drop(8)
        val xml = listing(listOf(key)).replace(key, split)
        val source = Wis2SynopSource(RecordingTransport { response(xml.encodeToByteArray()) })
        val result = assertIs<Wis2ReadResult.Available<List<Wis2SynopObject>>>(source.listDay(station, day))
        assertEquals(listOf(Wis2SynopObject(station, stamp, 12)), result.value)
    }

    @Test
    fun exactStationDayListingAndObjectAreBounded() {
        val payload = byteArrayOf(66, 85, 70, 82, 0, 0, 12, 4, 55, 55, 55, 55)
        val transport = RecordingTransport { request ->
            if (request.uri.rawQuery != null) response(listing(listOf(key)).encodeToByteArray())
            else response(payload)
        }
        val source = Wis2SynopSource(transport)
        val listed = assertIs<Wis2ReadResult.Available<List<Wis2SynopObject>>>(source.listDay(station, day))
        assertEquals(listOf(Wis2SynopObject(station, stamp, 12)), listed.value)
        assertTrue(assertIs<Wis2ReadResult.Available<ByteArray>>(source.fetch(listed.value.single())).value.contentEquals(payload))
        assertEquals(2, transport.requests.size)
        assertTrue(transport.requests.all { it.uri.scheme == "https" && it.uri.host == "wis2globalcache.s3.us-east-1.amazonaws.com" })
        assertEquals("list-type=2&prefix=${station.dayPrefix(day)}&max-keys=100", transport.requests[0].uri.rawQuery)
        assertEquals(128L * 1024, transport.requests[0].maxResponseBytes)
        assertEquals("/$key", transport.requests[1].uri.rawPath)
        assertEquals(4L * 1024, transport.requests[1].maxResponseBytes)
    }

    @Test
    fun rejectsForeignDuplicateMalformedAndUnsafeListing() {
        val valid = listing(listOf(key))
        val bad = listOf(
            listing(listOf(key.replace("26063", "27612"))),
            listing(listOf(key, key)),
            listing(listOf(key.replace("150000", "250000"))),
            valid.replace("<KeyCount>1", "<KeyCount>2"),
            valid.replace("<Size>12", "<Size>65537"),
            "<!DOCTYPE x>" + valid,
            valid.replace("<Prefix>", "<Prefix><unexpected/>"),
            valid.replace("<KeyCount>1</KeyCount>", ""),
        )
        bad.forEach { xml ->
            val source = Wis2SynopSource(RecordingTransport { response(xml.encodeToByteArray()) })
            assertEquals(Wis2ReadResult.Unavailable(Wis2ReadFailure.INVALID_DATA), source.listDay(station, day))
        }
        assertFailsWith<IllegalArgumentException> { Wis2SynopStation(Wis2SynopCentre.ROSHYDROMET, "../xx") }
    }

    @Test
    fun keepsObservedRevisionsSeparateAndSkipsOnlyKnownTemporaryNames() {
        val revision = "-1797261893.0"
        val datedRevision = "_20261214T152306Z-1797261893.0"
        val revised = station.objectKey(stamp, revision)
        val dated = station.objectKey(stamp, datedRevision)
        val temporary = key.removeSuffix(".bufr4") + ".90496290"
        val payload = byteArrayOf(66, 85, 70, 82, 0, 0, 12, 4, 55, 55, 55, 55)
        val transport = RecordingTransport { request ->
            if (request.uri.rawQuery != null) response(listing(listOf(dated, temporary, revised, key)).encodeToByteArray())
            else response(payload)
        }
        val source = Wis2SynopSource(transport)
        val refs = assertIs<Wis2ReadResult.Available<List<Wis2SynopObject>>>(source.listDay(station, day)).value
        assertEquals(listOf("", revision, datedRevision), refs.map { it.variant })
        assertTrue(refs.all { it.namedTime == stamp })
        source.fetch(refs.last())
        assertEquals("/$dated", transport.requests.last().uri.rawPath)
        assertFailsWith<IllegalArgumentException> { station.objectKey(stamp, "/../x") }

        val unknown = Wis2SynopSource(RecordingTransport {
            response(listing(listOf(key, key.removeSuffix(".bufr4") + ".unknown")).encodeToByteArray())
        })
        assertEquals(Wis2ReadResult.Unavailable(Wis2ReadFailure.INVALID_DATA), unknown.listDay(station, day))
    }

    @Test
    fun incompleteListingNeverReturnsPartialEvidence() {
        val source = Wis2SynopSource(RecordingTransport {
            response(listing(listOf(key), truncated = true).encodeToByteArray())
        })
        assertEquals(Wis2ReadResult.Unavailable(Wis2ReadFailure.INCOMPLETE_LIST), source.listDay(station, day))
    }

    @Test
    fun objectEnvelopeAndListedSizeMustAgree() {
        val valid = byteArrayOf(66, 85, 70, 82, 0, 0, 12, 4, 55, 55, 55, 55)
        val ref = Wis2SynopObject(station, stamp, 12)
        val bad = listOf(
            valid.copyOf(11),
            valid + byteArrayOf(0),
            valid.copyOf().apply { this[7] = 3 },
            valid.copyOf().apply { this[6] = 11 },
            valid.copyOf().apply { this[11] = 0 },
        )
        bad.forEach { body ->
            val source = Wis2SynopSource(RecordingTransport { response(body) })
            assertEquals(Wis2ReadResult.Unavailable(Wis2ReadFailure.INVALID_DATA), source.fetch(ref))
        }
        val unavailable = Wis2SynopSource(RecordingTransport { response(byteArrayOf(), 404) })
        assertEquals(Wis2ReadResult.Unavailable(Wis2ReadFailure.HTTP_STATUS, 404), unavailable.fetch(ref))
    }

    private fun listing(keys: List<String>, truncated: Boolean = false): String =
        "<ListBucketResult xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">" +
            "<Prefix>${station.dayPrefix(day)}</Prefix><KeyCount>${keys.size}</KeyCount><IsTruncated>$truncated</IsTruncated>" +
            keys.joinToString("") { "<Contents><Key>$it</Key><Size>12</Size></Contents>" } +
            "</ListBucketResult>"

    private fun response(body: ByteArray, status: Int = 200) =
        BoundedHttpsResult.Success(BoundedHttpsResponse(status, emptyMap(), body))

    private class RecordingTransport(private val responder: (BoundedHttpsRequest) -> BoundedHttpsResult) : BoundedHttpsTransport {
        val requests = mutableListOf<BoundedHttpsRequest>()

        override fun newCall(request: BoundedHttpsRequest): BoundedHttpsCall {
            requests += request
            return object : BoundedHttpsCall {
                override fun execute(): BoundedHttpsResult = responder(request)
                override fun cancel() = Unit
            }
        }
    }
}
