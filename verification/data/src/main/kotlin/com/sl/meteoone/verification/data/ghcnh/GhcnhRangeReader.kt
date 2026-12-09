package com.sl.meteoone.verification.data.ghcnh

import com.sl.meteoone.core.network.BoundedHttpsRequest
import com.sl.meteoone.core.network.BoundedHttpsResult
import com.sl.meteoone.core.network.BoundedHttpsTransport
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

private const val RANGE_CHUNK_BYTES = 4 * 1024 * 1024
private const val MAX_RANGE_YEAR_BYTES = 64L * 1024L * 1024L
private const val MAX_RANGE_REQUESTS = 16
private val CONTENT_RANGE = Regex("^bytes ([0-9]+)-([0-9]+)/([0-9]+)$")
private val STRONG_ETAG = Regex("^\"[!#-~]*\"$")

internal class GhcnhRangeFailure(val issue: GhcnhDiagnosticIssue) : IllegalStateException()

internal class GhcnhRangeReader(
    private val transport: BoundedHttpsTransport,
    private val chunkBytes: Int = RANGE_CHUNK_BYTES,
) {
    init {
        require(chunkBytes in 1..RANGE_CHUNK_BYTES)
    }

    fun lines(request: GhcnhObservationRequest): Sequence<String> = sequence {
        val line = ByteArrayOutputStream()
        var skipLf = false
        for (chunk in chunks(request)) {
            var index = 0
            while (index < chunk.size) {
                if (skipLf) {
                    skipLf = false
                    if (chunk[index] == 10.toByte()) {
                        index += 1
                        continue
                    }
                }
                val start = index
                while (index < chunk.size && chunk[index] != 10.toByte() && chunk[index] != 13.toByte()) {
                    index += 1
                }
                val count = index - start
                require(count <= GHCNH_MAX_PSV_LINE_BYTES - line.size()) { "GHCNh PSV line exceeds byte bound" }
                line.write(chunk, start, count)
                if (index < chunk.size) {
                    skipLf = chunk[index] == 13.toByte()
                    index += 1
                    yield(if (line.size() == 0) "" else decodeObservationUtf8(line.toByteArray()))
                    line.reset()
                }
            }
        }
        if (line.size() > 0) yield(decodeObservationUtf8(line.toByteArray()))
    }

    private fun chunks(request: GhcnhObservationRequest): Sequence<ByteArray> = sequence {
        val started = System.nanoTime()
        var offset = 0L
        var total: Long? = null
        var etag: String? = null
        var requests = 0
        while (total == null || offset < total) {
            if (++requests > MAX_RANGE_REQUESTS) tooLarge()
            checkDeadline(started)
            val requestedEnd = minOf(
                offset + chunkBytes - 1L,
                (total ?: MAX_RANGE_YEAR_BYTES) - 1L,
            )
            val headers = buildMap {
                put("Range", "bytes=$offset-$requestedEnd")
                put("Accept-Encoding", "identity")
                etag?.let { put("If-Match", it) }
            }
            val response = when (
                val result = transport.newCall(
                    BoundedHttpsRequest(request.uri, requestedEnd - offset + 1L, headers),
                ).execute()
            ) {
                is BoundedHttpsResult.Failure -> throw GhcnhRangeFailure(
                    result.toGhcnhIssue(GhcnhDiagnosticStage.YEAR_DOWNLOAD),
                )
                is BoundedHttpsResult.Success -> result.response
            }
            checkDeadline(started)
            if (response.statusCode != 206) {
                throw GhcnhRangeFailure(ghcnhHttpIssue(GhcnhDiagnosticStage.YEAR_DOWNLOAD, response.statusCode))
            }
            val encoding = response.headerValues("Content-Encoding")
            if (encoding.size > 1 || encoding.any { !it.equals("identity", ignoreCase = true) }) invalid()
            val currentTag = response.headerValues("ETag").singleOrNull() ?: invalid()
            if (currentTag.length > 256 || !STRONG_ETAG.matches(currentTag)) invalid()
            if (etag != null && etag != currentTag) invalid()

            val range = response.headerValues("Content-Range").singleOrNull()?.let(CONTENT_RANGE::matchEntire)
                ?: invalid()
            val start = range.groupValues[1].toLongOrNull() ?: invalid()
            val end = range.groupValues[2].toLongOrNull() ?: invalid()
            val length = range.groupValues[3].toLongOrNull() ?: invalid()
            if (length <= 0) invalid()
            if (length > MAX_RANGE_YEAR_BYTES || length > chunkBytes.toLong() * MAX_RANGE_REQUESTS) tooLarge()
            if (total != null && length != total) invalid()
            if (start != offset || end != minOf(requestedEnd, length - 1L) || end < start) invalid()
            if (response.body.size.toLong() != end - start + 1L) invalid()

            total = length
            etag = currentTag
            offset = end + 1L
            yield(response.body)
            checkDeadline(started)
        }
    }

    private fun checkDeadline(started: Long) {
        if (System.nanoTime() - started > TimeUnit.SECONDS.toNanos(45)) {
            throw GhcnhRangeFailure(GhcnhDiagnosticIssue(GhcnhDiagnosticStage.YEAR_DOWNLOAD, GhcnhDiagnosticReason.IO_TIMEOUT_OR_INTERRUPTED))
        }
    }

    private fun invalid(): Nothing =
        throw GhcnhRangeFailure(GhcnhDiagnosticIssue(GhcnhDiagnosticStage.YEAR_DOWNLOAD, GhcnhDiagnosticReason.INVALID_RESPONSE))

    private fun tooLarge(): Nothing =
        throw GhcnhRangeFailure(GhcnhDiagnosticIssue(GhcnhDiagnosticStage.YEAR_DOWNLOAD, GhcnhDiagnosticReason.RESPONSE_TOO_LARGE))
}
