package com.sl.meteoone.verification.data.ghcnh

import com.sl.meteoone.core.model.ForecastCoordinate
import com.sl.meteoone.core.network.BoundedHttpsCall
import com.sl.meteoone.core.network.BoundedHttpsFailureReason
import com.sl.meteoone.core.network.BoundedHttpsIoKind
import com.sl.meteoone.core.network.BoundedHttpsResponse
import com.sl.meteoone.core.network.BoundedHttpsResult
import com.sl.meteoone.core.network.BoundedHttpsTransport
import kotlin.test.Test
import kotlin.test.assertEquals

class GhcnhDiagnosticIssueTest {
    @Test
    fun catalogTransportHttpAndMalformedDataAreDistinct() {
        val issues = mutableListOf<GhcnhDiagnosticIssue>()
        val cases = listOf(
            BoundedHttpsResult.Failure(BoundedHttpsFailureReason.IO) to
                GhcnhDiagnosticIssue(GhcnhDiagnosticStage.CATALOG_DOWNLOAD, GhcnhDiagnosticReason.IO, endpoint = GhcnhEndpoint.NCEI),
            BoundedHttpsResult.Failure(BoundedHttpsFailureReason.IO, ioKind = BoundedHttpsIoKind.TLS) to
                GhcnhDiagnosticIssue(GhcnhDiagnosticStage.CATALOG_DOWNLOAD, GhcnhDiagnosticReason.IO_TLS, endpoint = GhcnhEndpoint.NCEI),
            BoundedHttpsResult.Failure(BoundedHttpsFailureReason.IO, ioKind = BoundedHttpsIoKind.DNS) to
                GhcnhDiagnosticIssue(GhcnhDiagnosticStage.CATALOG_DOWNLOAD, GhcnhDiagnosticReason.IO_DNS, endpoint = GhcnhEndpoint.NCEI),
            BoundedHttpsResult.Success(BoundedHttpsResponse(403, emptyMap(), byteArrayOf())) to
                GhcnhDiagnosticIssue(GhcnhDiagnosticStage.CATALOG_DOWNLOAD, GhcnhDiagnosticReason.HTTP_STATUS, 403, endpoint = GhcnhEndpoint.NCEI),
            BoundedHttpsResult.Success(BoundedHttpsResponse(200, emptyMap(), "bad".encodeToByteArray())) to
                GhcnhDiagnosticIssue(GhcnhDiagnosticStage.CATALOG_PARSE, GhcnhDiagnosticReason.INVALID_DATA, endpoint = GhcnhEndpoint.NCEI),
        )
        cases.forEach { (result, expected) ->
            issues.clear()
            val transport = BoundedHttpsTransport {
                object : BoundedHttpsCall {
                    override fun execute() = result
                    override fun cancel() = Unit
                }
            }
            val source = GhcnhStationCandidateSource(transport, onIssue = { issues.add(it) })
            assertEquals(GhcnhStationCandidatesResult.Unavailable, source.candidates(ForecastCoordinate(0.0, 0.0), null))
            assertEquals(listOf(expected), issues)
        }
    }
}
