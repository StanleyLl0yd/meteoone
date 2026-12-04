package com.sl.meteoone.verification.data.ghcnh

import com.sl.meteoone.core.network.BoundedHttpsCall
import com.sl.meteoone.core.network.BoundedHttpsRequest
import com.sl.meteoone.core.network.BoundedHttpsResponse
import com.sl.meteoone.core.network.BoundedHttpsResult
import com.sl.meteoone.core.network.BoundedHttpsTransport
import java.nio.charset.CharacterCodingException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GhcnhRangeReaderTest {
    private val request = GhcnhObservationRequestPlanner.plan("RSM00026063", 2026)

    @Test
    fun reconstructsUtf8AndMixedLineEndingsAcrossExactRanges() {
        val body = "aé\r\nb\rc\nlast".encodeToByteArray()
        val transport = RangeTransport(body)
        val lines = GhcnhRangeReader(transport, chunkBytes = 2).lines(request).toList()
        assertEquals(listOf("aé", "b", "c", "last"), lines)
        assertNull(transport.requests.first().headers["If-Match"])
        assertTrue(transport.requests.drop(1).all { it.headers["If-Match"] == "\"stable\"" })
        assertTrue(transport.requests.all { it.maxResponseBytes <= 2 && it.uri == request.uri })
        assertEquals("bytes=0-1", transport.requests.first().headers["Range"])
        assertEquals((body.size + 1) / 2, transport.requests.size)
    }

    @Test
    fun refusesWeakMissingDuplicateOrChangedValidators() {
        val mutations = listOf<(Int, Map<String, List<String>>) -> Map<String, List<String>>>(
            { _, headers -> headers - "ETag" },
            { _, headers -> headers + ("ETag" to listOf("W/\"stable\"")) },
            { _, headers -> headers + ("ETag" to listOf("\"stable\"", "\"stable\"")) },
            { index, headers -> if (index == 1) headers + ("ETag" to listOf("\"changed\"")) else headers },
        )
        mutations.forEach { mutate ->
            val transport = RangeTransport("a\nb\nc".encodeToByteArray(), mutate = mutate)
            val failure = assertFailsWith<GhcnhRangeFailure> {
                GhcnhRangeReader(transport, chunkBytes = 2).lines(request).toList()
            }
            assertEquals(GhcnhDiagnosticReason.INVALID_RESPONSE, failure.issue.reason)
        }
    }

    @Test
    fun refusesWrongRangeLengthAndRepresentationEncoding() {
        val mutations = listOf<(Int, Map<String, List<String>>) -> Map<String, List<String>>>(
            { _, headers -> headers + ("Content-Range" to listOf("bytes 1-2/5")) },
            { _, headers -> headers + ("Content-Range" to listOf("bytes 0-1/*")) },
            { index, headers -> if (index == 1) headers + ("Content-Range" to listOf("bytes 2-3/6")) else headers },
            { _, headers -> headers + ("Content-Encoding" to listOf("gzip")) },
        )
        mutations.forEach { mutate ->
            val transport = RangeTransport("a\nb\nc".encodeToByteArray(), mutate = mutate)
            assertEquals(GhcnhDiagnosticReason.INVALID_RESPONSE, assertFailsWith<GhcnhRangeFailure> {
                GhcnhRangeReader(transport, chunkBytes = 2).lines(request).toList()
            }.issue.reason)
        }
        val truncated = RangeTransport("a\nb\nc".encodeToByteArray(), truncate = true)
        assertEquals(GhcnhDiagnosticReason.INVALID_RESPONSE, assertFailsWith<GhcnhRangeFailure> {
            GhcnhRangeReader(truncated, chunkBytes = 2).lines(request).toList()
        }.issue.reason)
    }

    @Test
    fun refusesOversizedRepresentationAndPreconditionFailure() {
        val oversized = RangeTransport("abcd".encodeToByteArray(), mutate = { _, headers ->
            headers + ("Content-Range" to listOf("bytes 0-1/67108865"))
        })
        assertEquals(GhcnhDiagnosticReason.RESPONSE_TOO_LARGE, assertFailsWith<GhcnhRangeFailure> {
            GhcnhRangeReader(oversized, chunkBytes = 2).lines(request).toList()
        }.issue.reason)
        assertEquals(1, oversized.requests.size)

        val changed = RangeTransport("abcd".encodeToByteArray(), status = { index -> if (index == 1) 412 else 206 })
        val failure = assertFailsWith<GhcnhRangeFailure> {
            GhcnhRangeReader(changed, chunkBytes = 2).lines(request).toList()
        }
        assertEquals(GhcnhDiagnosticReason.HTTP_STATUS, failure.issue.reason)
        assertEquals(412, failure.issue.httpStatus)
    }

    @Test
    fun refusesInvalidUtf8AndOverlongLine() {
        val invalid = RangeTransport(byteArrayOf(0x61, 0xc3.toByte(), 0x28))
        assertFailsWith<CharacterCodingException> {
            GhcnhRangeReader(invalid, chunkBytes = 1).lines(request).toList()
        }
        val overlong = RangeTransport(ByteArray(GHCNH_MAX_PSV_LINE_BYTES + 1) { 0x61 })
        assertFailsWith<IllegalArgumentException> {
            GhcnhRangeReader(overlong).lines(request).toList()
        }
    }

    private class RangeTransport(
        private val body: ByteArray,
        private val mutate: (Int, Map<String, List<String>>) -> Map<String, List<String>> = { _, headers -> headers },
        private val status: (Int) -> Int = { 206 },
        private val truncate: Boolean = false,
    ) : BoundedHttpsTransport {
        val requests = mutableListOf<BoundedHttpsRequest>()

        override fun newCall(request: BoundedHttpsRequest): BoundedHttpsCall {
            val index = requests.size
            requests += request
            val (start, requestedEnd) = request.headers.getValue("Range").removePrefix("bytes=").split("-").map(String::toInt)
            val end = minOf(requestedEnd, body.lastIndex)
            val headers = mutate(index, mapOf(
                "Content-Range" to listOf("bytes $start-$end/${body.size}"),
                "ETag" to listOf("\"stable\""),
            ))
            val payload = body.copyOfRange(start, end + 1).let { if (truncate) it.copyOf(it.size - 1) else it }
            return object : BoundedHttpsCall {
                override fun execute(): BoundedHttpsResult =
                    BoundedHttpsResult.Success(BoundedHttpsResponse(status(index), headers, payload))
                override fun cancel() = Unit
            }
        }
    }
}
