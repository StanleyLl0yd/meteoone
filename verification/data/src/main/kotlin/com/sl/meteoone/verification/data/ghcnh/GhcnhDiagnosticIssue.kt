package com.sl.meteoone.verification.data.ghcnh

import com.sl.meteoone.core.network.BoundedHttpsFailureReason
import com.sl.meteoone.core.network.BoundedHttpsIoKind
import com.sl.meteoone.core.network.BoundedHttpsResult

enum class GhcnhDiagnosticStage {
    CATALOG_DOWNLOAD,
    CATALOG_PARSE,
    AVAILABILITY_DOWNLOAD,
    AVAILABILITY_PARSE,
    STATION_SELECTION,
    YEAR_DOWNLOAD,
    YEAR_PARSE,
    NORMALIZATION,
}

enum class GhcnhDiagnosticReason {
    IO,
    IO_DNS,
    IO_CONNECTION,
    IO_TIMEOUT_OR_INTERRUPTED,
    IO_TLS,
    IO_PROTOCOL,
    RESPONSE_TOO_LARGE,
    INVALID_RESPONSE,
    CANCELLED,
    HTTP_STATUS,
    INVALID_DATA,
    NO_ELIGIBLE_STATIONS,
    NO_USABLE_OBSERVATIONS,
    RECENTLY_MISSING,
}

data class GhcnhDiagnosticIssue(
    val stage: GhcnhDiagnosticStage,
    val reason: GhcnhDiagnosticReason,
    val httpStatus: Int? = null,
    val endpoint: GhcnhEndpoint? = null,
) {
    init {
        require(httpStatus == null || (reason == GhcnhDiagnosticReason.HTTP_STATUS && httpStatus in 100..599))
    }
}

internal fun BoundedHttpsResult.Failure.toGhcnhIssue(stage: GhcnhDiagnosticStage): GhcnhDiagnosticIssue =
    GhcnhDiagnosticIssue(
        stage = stage,
        reason = if (httpStatus != null) GhcnhDiagnosticReason.HTTP_STATUS else when (reason) {
            BoundedHttpsFailureReason.IO -> when (ioKind) {
                BoundedHttpsIoKind.DNS -> GhcnhDiagnosticReason.IO_DNS
                BoundedHttpsIoKind.CONNECTION -> GhcnhDiagnosticReason.IO_CONNECTION
                BoundedHttpsIoKind.TIMEOUT_OR_INTERRUPTED -> GhcnhDiagnosticReason.IO_TIMEOUT_OR_INTERRUPTED
                BoundedHttpsIoKind.TLS -> GhcnhDiagnosticReason.IO_TLS
                BoundedHttpsIoKind.PROTOCOL -> GhcnhDiagnosticReason.IO_PROTOCOL
                null -> GhcnhDiagnosticReason.IO
            }
            BoundedHttpsFailureReason.RESPONSE_TOO_LARGE -> GhcnhDiagnosticReason.RESPONSE_TOO_LARGE
            BoundedHttpsFailureReason.INVALID_RESPONSE -> GhcnhDiagnosticReason.INVALID_RESPONSE
            BoundedHttpsFailureReason.CANCELLED -> GhcnhDiagnosticReason.CANCELLED
        },
        httpStatus = httpStatus,
    )

internal fun ghcnhHttpIssue(stage: GhcnhDiagnosticStage, statusCode: Int): GhcnhDiagnosticIssue =
    GhcnhDiagnosticIssue(stage, GhcnhDiagnosticReason.HTTP_STATUS, statusCode.takeIf { it in 100..599 })
