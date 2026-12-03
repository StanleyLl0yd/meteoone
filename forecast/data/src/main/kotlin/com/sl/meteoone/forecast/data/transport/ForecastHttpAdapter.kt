package com.sl.meteoone.forecast.data.transport

import com.sl.meteoone.core.network.BoundedHttpsCall
import com.sl.meteoone.core.network.BoundedHttpsFailureReason
import com.sl.meteoone.core.network.BoundedHttpsRequest
import com.sl.meteoone.core.network.BoundedHttpsResponse
import com.sl.meteoone.core.network.BoundedHttpsResult
import com.sl.meteoone.core.network.BoundedHttpsTransport
import com.sl.meteoone.forecast.data.ecmwf.EcmwfFieldRangePlan
import com.sl.meteoone.forecast.data.openmeteo.OpenMeteoForecastRequest
import com.sl.meteoone.forecast.data.openmeteo.OpenMeteoSingleRunRequest
import com.sl.meteoone.forecast.data.openmeteo.OPEN_METEO_SINGLE_RUN_MINIMUM_REQUEST_SPACING
import com.sl.meteoone.forecast.data.source.OfficialSourceRequest
import java.time.Duration

private val CONTENT_RANGE = Regex("^bytes ([0-9]+)-([0-9]+)/([0-9]+|\\*)$")

internal class ForecastHttpAdapter(
    private val transport: BoundedHttpsTransport,
    private val executionPolicy: ForecastRequestExecutionPolicy = ForecastRequestExecutionPolicy(),
) {
    fun newOrdinaryCall(request: OfficialSourceRequest): BoundedHttpsCall =
        validatingCall(
            request = BoundedHttpsRequest(
                uri = request.uri,
                maxResponseBytes = request.maxResponseBytes,
            ),
            minimumRequestSpacing = request.minimumRequestSpacing,
            validator = ::validateOrdinaryResponse,
        )

    fun newOrdinaryCall(request: OpenMeteoForecastRequest): BoundedHttpsCall =
        validatingCall(
            request = BoundedHttpsRequest(
                uri = request.uri,
                maxResponseBytes = request.maxResponseBytes,
            ),
            minimumRequestSpacing = Duration.ZERO,
            validator = ::validateOrdinaryResponse,
        )

    fun newOrdinaryCall(request: OpenMeteoSingleRunRequest): BoundedHttpsCall =
        validatingCall(
            request = BoundedHttpsRequest(
                uri = request.uri,
                maxResponseBytes = request.maxResponseBytes,
            ),
            minimumRequestSpacing = OPEN_METEO_SINGLE_RUN_MINIMUM_REQUEST_SPACING,
            validator = ::validateOrdinaryResponse,
        )

    fun newFieldRangeCall(plan: EcmwfFieldRangePlan): BoundedHttpsCall =
        validatingCall(
            request = BoundedHttpsRequest(
                uri = plan.request.uri,
                maxResponseBytes = plan.request.maxResponseBytes,
                headers = mapOf(
                    "Range" to plan.range.headerValue,
                    "Accept-Encoding" to "identity",
                ),
            ),
            minimumRequestSpacing = plan.request.minimumRequestSpacing,
        ) { response -> validateEcmwfRangeResponse(response, plan) }

    private fun validatingCall(
        request: BoundedHttpsRequest,
        minimumRequestSpacing: Duration,
        validator: (BoundedHttpsResponse) -> BoundedHttpsResult,
    ): BoundedHttpsCall = executionPolicy.newCall(
        host = requireNotNull(request.uri.host),
        minimumRequestSpacing = minimumRequestSpacing,
    ) {
        ValidatingBoundedHttpsCall(
            delegate = transport.newCall(request),
            validator = validator,
        )
    }
}

private class ValidatingBoundedHttpsCall(
    private val delegate: BoundedHttpsCall,
    private val validator: (BoundedHttpsResponse) -> BoundedHttpsResult,
) : BoundedHttpsCall {
    override fun execute(): BoundedHttpsResult = when (val result = delegate.execute()) {
        is BoundedHttpsResult.Failure -> result
        is BoundedHttpsResult.Success -> validator(result.response)
    }

    override fun cancel() {
        delegate.cancel()
    }
}

private fun validateOrdinaryResponse(response: BoundedHttpsResponse): BoundedHttpsResult =
    if (response.statusCode == 200) {
        BoundedHttpsResult.Success(response)
    } else {
        invalidResponse(response.statusCode)
    }

private fun validateEcmwfRangeResponse(
    response: BoundedHttpsResponse,
    plan: EcmwfFieldRangePlan,
): BoundedHttpsResult {
    if (response.statusCode != 206) return invalidResponse(response.statusCode)
    if (response.body.size.toLong() != plan.range.length) return invalidResponse()

    val contentRanges = response.headerValues("Content-Range")
    if (contentRanges.size != 1) return invalidResponse()

    val match = CONTENT_RANGE.matchEntire(contentRanges.single()) ?: return invalidResponse()
    val start = match.groupValues[1].toLongOrNull() ?: return invalidResponse()
    val end = match.groupValues[2].toLongOrNull() ?: return invalidResponse()
    if (start != plan.range.offset || end != plan.range.inclusiveEnd) return invalidResponse()

    val totalToken = match.groupValues[3]
    if (totalToken != "*") {
        val total = totalToken.toLongOrNull() ?: return invalidResponse()
        if (total <= end) return invalidResponse()
    }

    return BoundedHttpsResult.Success(response)
}

private fun invalidResponse(statusCode: Int? = null): BoundedHttpsResult.Failure =
    BoundedHttpsResult.Failure(
        reason = BoundedHttpsFailureReason.INVALID_RESPONSE,
        httpStatus = statusCode?.takeIf { it in 100..599 },
    )

internal class ForecastTransportFailure(
    val failure: BoundedHttpsResult.Failure,
    label: String,
) : IllegalStateException("$label transport failed: ${failure.reason}")

internal fun BoundedHttpsCall.requireBody(label: String): ByteArray =
    when (val result = execute()) {
        is BoundedHttpsResult.Success -> result.response.body
        is BoundedHttpsResult.Failure -> throw ForecastTransportFailure(result, label)
    }
