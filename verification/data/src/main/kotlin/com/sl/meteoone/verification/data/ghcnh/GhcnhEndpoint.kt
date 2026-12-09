package com.sl.meteoone.verification.data.ghcnh

enum class GhcnhEndpoint(internal val host: String, internal val root: String) {
    NCEI("www.ncei.noaa.gov", "/oa/global-historical-climatology-network/hourly"),
    NODD("noaa-ghcnh-pds.s3.amazonaws.com", "/hourly"),
}

internal val GHCNH_PRODUCTION_ENDPOINTS = listOf(GhcnhEndpoint.NODD, GhcnhEndpoint.NCEI)

internal fun GhcnhDiagnosticIssue.canFailOver(catalog: Boolean = false): Boolean =
    when (reason) {
        GhcnhDiagnosticReason.IO,
        GhcnhDiagnosticReason.IO_DNS,
        GhcnhDiagnosticReason.IO_CONNECTION,
        GhcnhDiagnosticReason.IO_TIMEOUT_OR_INTERRUPTED,
        GhcnhDiagnosticReason.IO_TLS,
        GhcnhDiagnosticReason.IO_PROTOCOL -> true
        GhcnhDiagnosticReason.HTTP_STATUS ->
            httpStatus == 408 || (httpStatus != null && httpStatus in 500..599) || (catalog && httpStatus == 404)
        else -> false
    }
