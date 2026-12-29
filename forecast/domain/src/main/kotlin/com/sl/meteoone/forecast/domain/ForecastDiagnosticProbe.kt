package com.sl.meteoone.forecast.domain

import com.sl.meteoone.core.model.ForecastProvider
import com.sl.meteoone.core.model.ModelFamily

/** Opt-in, aggregate-only evidence. Implementations must never receive location or raw payload data. */
// Qodana scans this module independently and cannot see implementations/callers in Android modules.
// These no-op methods are intentional cross-module extension points, not removable dead code.
@Suppress("unused")
interface ForecastDiagnosticProbe {
    val collecting: Boolean get() = false
    fun sourceResult(provider: ForecastProvider, family: ModelFamily, succeeded: Boolean) {}
    fun sourceHorizonResult(provider: ForecastProvider, family: ModelFamily, usable: Boolean) {}
    fun sourceTiming(provider: ForecastProvider, family: ModelFamily, succeeded: Boolean, elapsedMillis: Long, completionMillis: Long) {}
    fun nativeDecodeSucceeded(provider: ForecastProvider) {}
    fun sourceFailure(provider: ForecastProvider, family: ModelFamily, failure: ForecastDiagnosticFailure) {}
    fun m4ObservationIssue(failure: ForecastDiagnosticFailure) {}
    fun weightDecision(
        parameter: ForecastWeightParameter,
        measured: Boolean,
        fallback: ForecastDiagnosticFallbackReason?,
    ) {}
    fun m4RunAcquisition(attempted: Boolean) {}
    fun m4StoredRuns(count: Int) {}
    fun m4ObservationSource(source: ForecastObservationSource?) {}
    fun m4PrecipitationObservations(count: Int, overlaps: Int) {}
    fun m4Evidence(observationCount: Int, samples: Map<ForecastWeightParameter, Int>) {}
    fun m4Stage(stage: M4DiagnosticStage) {}
    fun m4RunResults(acquired: Int, failed: Int, retained: Int, skipped: Int = 0) {}
    fun m4IndividualRunResults(acquired: Int, failed: Int, inserted: Int) {}
    fun m4PublicationHints(count: Int) {}
    fun m4Failure(kind: M4DiagnosticFailureKind = M4DiagnosticFailureKind.UNEXPECTED) {}
    fun refreshTiming(stage: ForecastDiagnosticTiming, elapsedMillis: Long) {}
}

object NoOpForecastDiagnosticProbe : ForecastDiagnosticProbe

// Android adapters emit these diagnostic codes outside the JVM inspection scope.
@Suppress("unused")
enum class M4DiagnosticStage {
    HISTORY_READ,
    RUN_PLANNING,
    EXACT_RUN_ACQUISITION,
    HISTORY_ARCHIVE,
    HISTORY_REREAD,
    OBSERVATION_READ,
    STATION_ACQUISITION,
    OBSERVATION_ACQUISITION,
    OBSERVATION_ARCHIVE,
    SAMPLE_MATCHING,
}

@Suppress("unused")
enum class M4DiagnosticFailureKind {
    INVALID_ARGUMENT,
    INVALID_STATE,
    DATABASE,
    IO,
    SECURITY,
    LINKAGE,
    UNEXPECTED,
}

@Suppress("unused")
enum class ForecastDiagnosticTiming {
    M4_PREPARATION,
    FORECAST_ACQUISITION,
    FUSION,
    REFRESH_TOTAL,
}

enum class ForecastDiagnosticFallbackReason {
    INVALID_LEAD,
    SINGLE_MODEL_FAMILY,
    MISSING_EVIDENCE,
    SPARSE_EVIDENCE,
    STALE_EVIDENCE,
    INSUFFICIENT_REGION_DIVERSITY,
    IMMATERIAL_ADVANTAGE,
    UNSTABLE_EVIDENCE,
    EVALUATION_ERROR,
}

@Suppress("unused")
enum class ForecastDiagnosticStage {
    REQUEST_PLAN,
    FORECAST_DOWNLOAD,
    ECMWF_INDEX_DOWNLOAD,
    ECMWF_INDEX_SELECTION,
    ECMWF_RANGE_DOWNLOAD,
    DWD_GEOMETRY,
    GRIB_DECODE,
    FORECAST_MAPPING,
    SOURCE_EXECUTION,
    SOURCE_IDENTITY,
    HORIZON_SELECTION,
    GHCNH_CATALOG_DOWNLOAD,
    GHCNH_CATALOG_PARSE,
    GHCNH_AVAILABILITY_DOWNLOAD,
    GHCNH_AVAILABILITY_PARSE,
    GHCNH_STATION_SELECTION,
    GHCNH_SUPPLEMENT,
    GHCNH_YEAR_DOWNLOAD,
    GHCNH_YEAR_PARSE,
    GHCNH_NORMALIZATION,
    WIS2_ACQUISITION,
}

@Suppress("unused")
enum class ForecastDiagnosticFailureReason {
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
    NATIVE_LINKAGE,
    UNEXPECTED,
    OUTSIDE_HORIZON,
    NO_ELIGIBLE_STATIONS,
    NO_USABLE_OBSERVATIONS,
    RECENTLY_MISSING,
}

@Suppress("unused")
enum class ForecastObservationEndpoint { NCEI, NODD }

@Suppress("unused")
enum class ForecastObservationSource { GHCNH, WIS2 }

data class ForecastDiagnosticFailure(
    val stage: ForecastDiagnosticStage,
    val reason: ForecastDiagnosticFailureReason,
    val httpStatus: Int? = null,
    val observationEndpoint: ForecastObservationEndpoint? = null,
) {
    init {
        require(httpStatus == null || (reason == ForecastDiagnosticFailureReason.HTTP_STATUS && httpStatus in 100..599))
    }
}
