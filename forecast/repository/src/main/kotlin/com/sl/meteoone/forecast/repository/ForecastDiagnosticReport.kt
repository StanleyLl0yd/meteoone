package com.sl.meteoone.forecast.repository

import com.sl.meteoone.core.model.ForecastProvider
import com.sl.meteoone.core.model.ModelFamily
import com.sl.meteoone.forecast.domain.ForecastDiagnosticFallbackReason
import com.sl.meteoone.forecast.domain.ForecastDiagnosticFailure
import com.sl.meteoone.forecast.domain.ForecastDiagnosticProbe
import com.sl.meteoone.forecast.domain.ForecastDiagnosticTiming
import com.sl.meteoone.forecast.domain.ForecastWeightParameter
import com.sl.meteoone.forecast.domain.ForecastObservationSource
import com.sl.meteoone.forecast.domain.M4DiagnosticStage
import com.sl.meteoone.forecast.domain.M4DiagnosticFailureKind
import java.time.Instant

private const val MAX_DIAGNOSTIC_COUNT = 10_000
private const val MAX_DIAGNOSTIC_DURATION_MS = 3_600_000L

data class ForecastDiagnosticSource(
    val provider: ForecastProvider,
    val family: ModelFamily,
    val succeeded: Boolean,
    val nativeDecodeSuccesses: Int,
    val failure: ForecastDiagnosticFailure? = null,
) {
    val officialGribSelected: Boolean
        get() = succeeded && nativeDecodeSuccesses > 0 &&
            provider in setOf(
                ForecastProvider.NOAA_NOMADS,
                ForecastProvider.ECMWF_OPEN_DATA,
                ForecastProvider.DWD_OPEN_DATA,
            )
}

data class ForecastDiagnosticWeight(
    val parameter: ForecastWeightParameter,
    val measured: Boolean,
    val fallback: ForecastDiagnosticFallbackReason?,
    val count: Int,
)

data class ForecastM4RunResults(
    val acquired: Int,
    val failed: Int,
    val retained: Int,
    val skipped: Int = 0,
)

data class ForecastM4IndividualRunResults(
    val acquired: Int,
    val failed: Int,
    val inserted: Int,
)

data class ForecastM4DeliveredRunResults(
    val inserted: Int = 0,
    val retained: Int = 0,
    val ineligible: Int = 0,
    val failed: Boolean = false,
)

data class ForecastDiagnosticReport(
    val capturedAt: Instant,
    val refreshOutcome: ForecastRefreshResult,
    val sources: List<ForecastDiagnosticSource>,
    val exactRunAcquisitionAttempted: Boolean,
    val storedRuns: Int,
    val ghcnhObservations: Int,
    val samples: Map<ForecastWeightParameter, Int>,
    val weights: List<ForecastDiagnosticWeight>,
    val m4Failed: Boolean,
    val observationIssues: Map<ForecastDiagnosticFailure, Int> = emptyMap(),
    val timingsMillis: Map<ForecastDiagnosticTiming, Long> = emptyMap(),
    val m4RunResults: ForecastM4RunResults? = null,
    val m4FailureStage: M4DiagnosticStage? = null,
    val m4FailureKind: M4DiagnosticFailureKind? = null,
    val wis2Observations: Int = 0,
    val selectedObservationSource: ForecastObservationSource? = null,
    val m4DeliveredRunResults: ForecastM4DeliveredRunResults? = null,
    val m4IndividualRunResults: ForecastM4IndividualRunResults? = null,
    val m4PublicationHints: Int? = null,
    val officialRainOverlaps: Int = 0,
    val precipitationObservationCount: Int = 0,
) {
    /** Strict field allowlist: no coordinates, station IDs, paths, URLs or network exceptions. */
    fun sanitizedText(version: String, abi: String): String = buildString {
        appendLine("MeteoOne device diagnostics")
        val safeVersion = version.takeIf { it.matches(Regex("[0-9]+\\.[0-9]+\\.[0-9]+")) }
            ?: "unknown"
        val safeAbi = abi.takeIf { it in setOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86") }
            ?: "unknown"
        appendLine("Version: $safeVersion")
        appendLine("ABI: $safeAbi")
        appendLine("UTC: $capturedAt")
        val outcome = when (refreshOutcome) {
            ForecastRefreshResult.Updated -> "updated"
            ForecastRefreshResult.UpdatedWithDegradation -> "updated_degraded"
            ForecastRefreshResult.Unavailable -> "unavailable"
            ForecastRefreshResult.Failed -> "failed"
        }
        appendLine("Refresh: $outcome")
        sources.forEach {
            appendLine(
                "Source: ${it.provider.name}/${it.family.name} " +
                    "success=${it.succeeded} officialGrib=${it.officialGribSelected} " +
                    "nativeDecodeSuccesses=${it.nativeDecodeSuccesses}" +
                    (it.failure?.let { failure -> " ${failure.sanitizedFields()}" } ?: ""),
            )
        }
        appendLine("M4 exact run attempted: $exactRunAcquisitionAttempted")
        m4RunResults?.let {
            appendLine("M4 exact run results: acquired=${it.acquired} failed=${it.failed} retained=${it.retained} skipped=${it.skipped}")
        }
        m4PublicationHints?.let { appendLine("M4 publication hints: $it") }
        m4IndividualRunResults?.let {
            appendLine("M4 individual run results: acquired=${it.acquired} failed=${it.failed} inserted=${it.inserted}")
        }
        appendLine("M4 stored runs: $storedRuns")
        m4DeliveredRunResults?.let {
            appendLine(
                "M4 delivered run results: inserted=${it.inserted} retained=${it.retained} " +
                    "ineligible=${it.ineligible} failed=${it.failed}",
            )
        }
        appendLine("M4 GHCNh observations: $ghcnhObservations")
        appendLine("Official rain interval overlaps (coverage only): $officialRainOverlaps")
        appendLine("M4 GHCNh precipitation intervals: $precipitationObservationCount")
        appendLine("M4 WIS2 observations: $wis2Observations")
        appendLine("M4 observation source: ${selectedObservationSource?.name ?: "NONE"}")
        observationIssues.forEach { (issue, count) ->
            val source = if (issue.stage.name.startsWith("WIS2_")) "WIS2" else "GHCNh"
            appendLine("M4 $source issue: ${issue.sanitizedFields()} count=$count")
        }
        ForecastWeightParameter.entries.forEach { parameter ->
            appendLine("M4 ${parameter.name} samples: ${samples[parameter] ?: 0}")
        }
        if (weights.isEmpty()) appendLine("Weight decisions: not_evaluated")
        weights.forEach {
            appendLine(
                "Weight ${it.parameter.name}: ${if (it.measured) "measured" else "equal_fallback"} " +
                    "reason=${it.fallback?.name ?: "NONE"} count=${it.count}",
            )
        }
        appendLine("M4 preparation failed: $m4Failed")
        if (m4Failed) {
            appendLine("M4 failure: stage=${m4FailureStage?.name ?: "UNKNOWN"} kind=${m4FailureKind?.name ?: "UNKNOWN"}")
        }
        ForecastDiagnosticTiming.entries.forEach { stage ->
            timingsMillis[stage]?.let { appendLine("Timing ${stage.name}: ${it} ms") }
        }
    }
}

private fun ForecastDiagnosticFailure.sanitizedFields(): String =
    "stage=${stage.name} reason=${reason.name}" + (httpStatus?.let { " httpStatus=$it" } ?: "") +
        (observationEndpoint?.let { " endpoint=${it.name}" } ?: "")

/** Bounded process-local evidence for explicit diagnostics and ordinary refresh. */
internal class RefreshDiagnosticRecorder : ForecastDiagnosticProbe {
    private var active = false
    private var foregroundActive = false
    private data class ForegroundSourceTiming(
        val succeeded: Boolean,
        val elapsedMillis: Long,
        val completionMillis: Long,
    )

    private val foregroundSources = linkedMapOf<Pair<ForecastProvider, ModelFamily>, ForegroundSourceTiming>()
    private val foregroundFailures = mutableMapOf<Pair<ForecastProvider, ModelFamily>, ForecastDiagnosticFailure>()
    private val foregroundHorizonResults = mutableMapOf<Pair<ForecastProvider, ModelFamily>, Boolean>()
    private var lastForegroundSources = ""

    @Synchronized
    fun startForeground() {
        clearForeground()
        foregroundActive = true
    }

    @Synchronized
    fun finishForeground() {
        lastForegroundSources = foregroundSources.entries.joinToString("\n", postfix = "\n") { (identity, timing) ->
            val horizonUsable = foregroundHorizonResults[identity]
            val failure = foregroundFailures[identity].takeIf { !timing.succeeded || horizonUsable == false }
            "Foreground source: ${identity.first.name}/${identity.second.name} success=${timing.succeeded} " +
                "elapsedMs=${timing.elapsedMillis} completionMs=${timing.completionMillis}" +
                (horizonUsable?.let { " horizonUsable=$it" } ?: "") +
                (failure?.let { " firstFailure: ${it.sanitizedFields()}" } ?: "")
        }
        foregroundActive = false
        clearForeground()
    }

    @Synchronized
    fun discardForeground() {
        foregroundActive = false
        clearForeground()
    }

    private fun clearForeground() {
        foregroundSources.clear()
        foregroundFailures.clear()
        foregroundHorizonResults.clear()
    }

    @Synchronized
    fun foregroundSourceText(): String = lastForegroundSources

    @Synchronized
    override fun sourceTiming(provider: ForecastProvider, family: ModelFamily, succeeded: Boolean, elapsedMillis: Long, completionMillis: Long) {
        val identity = provider to family
        if (foregroundActive && (identity in foregroundSources || foregroundSources.size < 8)) {
            foregroundSources[identity] = ForegroundSourceTiming(
                succeeded,
                elapsedMillis.coerceIn(0, MAX_DIAGNOSTIC_DURATION_MS),
                completionMillis.coerceIn(0, MAX_DIAGNOSTIC_DURATION_MS),
            )
        }
    }

    override val collecting: Boolean
        @Synchronized get() = active
    private val sourceResults = linkedMapOf<Pair<ForecastProvider, ModelFamily>, Boolean>()
    private val decoded = mutableMapOf<ForecastProvider, Int>()
    private val sourceFailures = mutableMapOf<Pair<ForecastProvider, ModelFamily>, ForecastDiagnosticFailure>()
    private val observationIssueCounts = linkedMapOf<ForecastDiagnosticFailure, Int>()
    private val weightCounts =
        linkedMapOf<Triple<ForecastWeightParameter, Boolean, ForecastDiagnosticFallbackReason?>, Int>()
    private var attemptedRuns = false
    private var runCount = 0
    private var overlapsCount = 0
    private var rainCount = 0
    private var observationCount = 0
    private var selectedObservationSource: ForecastObservationSource? = null
    private var sampleCounts = emptyMap<ForecastWeightParameter, Int>()
    private var preparationFailed = false
    private var m4CurrentStage: M4DiagnosticStage? = null
    private var failureKind: M4DiagnosticFailureKind? = null
    private var runResults: ForecastM4RunResults? = null
    private var deliveredRunResults: ForecastM4DeliveredRunResults? = null
    private var individualRunResults: ForecastM4IndividualRunResults? = null
    private var publicationHintCount: Int? = null
    private val timingsMillis = mutableMapOf<ForecastDiagnosticTiming, Long>()

    @Synchronized
    fun start() {
        clear()
        active = true
    }

    @Synchronized
    fun discard() {
        active = false
        clear()
    }

    @Synchronized
    fun finish(outcome: ForecastRefreshResult, at: Instant): ForecastDiagnosticReport {
        check(active)
        active = false
        val result = ForecastDiagnosticReport(
            capturedAt = at,
            refreshOutcome = outcome,
            sources = sourceResults.map { (identity, success) ->
                ForecastDiagnosticSource(
                    provider = identity.first,
                    family = identity.second,
                    succeeded = success,
                    nativeDecodeSuccesses = decoded[identity.first] ?: 0,
                    failure = if (success) null else sourceFailures[identity],
                )
            },
            exactRunAcquisitionAttempted = attemptedRuns,
            storedRuns = runCount,
            precipitationObservationCount = rainCount,
            officialRainOverlaps = overlapsCount,
            ghcnhObservations = if (selectedObservationSource == ForecastObservationSource.WIS2) 0 else observationCount,
            wis2Observations = if (selectedObservationSource == ForecastObservationSource.WIS2) observationCount else 0,
            selectedObservationSource = selectedObservationSource,
            samples = sampleCounts.toMap(),
            weights = weightCounts.map { (identity, count) ->
                ForecastDiagnosticWeight(
                    parameter = identity.first,
                    measured = identity.second,
                    fallback = identity.third,
                    count = count,
                )
            },
            m4Failed = preparationFailed,
            observationIssues = observationIssueCounts.toMap(),
            timingsMillis = timingsMillis.toMap(),
            m4RunResults = runResults,
            m4DeliveredRunResults = deliveredRunResults,
            m4IndividualRunResults = individualRunResults,
            m4PublicationHints = publicationHintCount,
            m4FailureStage = m4CurrentStage.takeIf { preparationFailed },
            m4FailureKind = failureKind,
        )
        clear()
        return result
    }

    @Synchronized
    override fun sourceResult(provider: ForecastProvider, family: ModelFamily, succeeded: Boolean) {
        val identity = provider to family
        if (active && sourceResults.size < 8) sourceResults[identity] = succeeded
    }

    @Synchronized
    override fun sourceHorizonResult(provider: ForecastProvider, family: ModelFamily, usable: Boolean) {
        val identity = provider to family
        if (foregroundActive && (identity in foregroundHorizonResults || foregroundHorizonResults.size < 8)) {
            foregroundHorizonResults[identity] = usable
        }
    }

    @Synchronized
    override fun sourceFailure(provider: ForecastProvider, family: ModelFamily, failure: ForecastDiagnosticFailure) {
        val identity = provider to family
        if (active && sourceFailures.size < 8) sourceFailures.putIfAbsent(identity, failure)
        if (foregroundActive && foregroundFailures.size < 8) foregroundFailures.putIfAbsent(identity, failure)
    }

    @Synchronized
    override fun m4ObservationIssue(failure: ForecastDiagnosticFailure) {
        if (!active || (failure !in observationIssueCounts && observationIssueCounts.size >= 32)) return
        observationIssueCounts[failure] = increment(observationIssueCounts[failure] ?: 0)
    }

    @Synchronized
    override fun nativeDecodeSucceeded(provider: ForecastProvider) {
        if (active) decoded[provider] = increment(decoded[provider] ?: 0)
    }

    @Synchronized
    override fun weightDecision(
        parameter: ForecastWeightParameter,
        measured: Boolean,
        fallback: ForecastDiagnosticFallbackReason?,
    ) {
        if (!active) return
        val key = Triple(parameter, measured, fallback)
        weightCounts[key] = increment(weightCounts[key] ?: 0)
    }

    @Synchronized
    override fun m4RunAcquisition(attempted: Boolean) {
        if (active) attemptedRuns = attempted
    }

    @Synchronized
    override fun m4StoredRuns(count: Int) {
        if (active) runCount = count.coerceIn(0, MAX_DIAGNOSTIC_COUNT)
    }

    @Synchronized
    override fun m4ObservationSource(source: ForecastObservationSource?) {
        if (active) selectedObservationSource = source
    }

    @Synchronized
    override fun m4PrecipitationObservations(count: Int, overlaps: Int) {
        if (active) overlapsCount = overlaps.coerceIn(0, MAX_DIAGNOSTIC_COUNT)
        if (active) rainCount = count.coerceIn(0, MAX_DIAGNOSTIC_COUNT)
    }

    @Synchronized
    override fun m4Evidence(observationCount: Int, samples: Map<ForecastWeightParameter, Int>) {
        if (!active) return
        this.observationCount = observationCount.coerceIn(0, MAX_DIAGNOSTIC_COUNT)
        sampleCounts = samples.mapValues { (_, count) -> count.coerceIn(0, MAX_DIAGNOSTIC_COUNT) }
    }

    @Synchronized
    override fun m4Stage(stage: M4DiagnosticStage) {
        if (active && !preparationFailed) m4CurrentStage = stage
    }

    @Synchronized
    override fun m4RunResults(acquired: Int, failed: Int, retained: Int, skipped: Int) {
        if (!active) return
        runResults = ForecastM4RunResults(
            acquired.coerceIn(0, MAX_DIAGNOSTIC_COUNT),
            failed.coerceIn(0, MAX_DIAGNOSTIC_COUNT),
            retained.coerceIn(0, MAX_DIAGNOSTIC_COUNT),
            skipped.coerceIn(0, MAX_DIAGNOSTIC_COUNT),
        )
    }

    @Synchronized
    override fun m4PublicationHints(count: Int) {
        if (active) publicationHintCount = count.coerceIn(0, 3)
    }

    @Synchronized
    override fun m4IndividualRunResults(acquired: Int, failed: Int, inserted: Int) {
        if (!active) return
        val safeAcquired = acquired.coerceIn(0, MAX_DIAGNOSTIC_COUNT)
        individualRunResults = ForecastM4IndividualRunResults(
            safeAcquired,
            failed.coerceIn(0, MAX_DIAGNOSTIC_COUNT),
            inserted.coerceIn(0, safeAcquired),
        )
    }

    @Synchronized
    fun m4DeliveredRunResults(result: ForecastM4DeliveredRunResults) {
        if (!active) return
        deliveredRunResults = result.copy(
            inserted = result.inserted.coerceIn(0, MAX_DIAGNOSTIC_COUNT),
            retained = result.retained.coerceIn(0, MAX_DIAGNOSTIC_COUNT),
            ineligible = result.ineligible.coerceIn(0, MAX_DIAGNOSTIC_COUNT),
        )
    }

    @Synchronized
    override fun m4Failure(kind: M4DiagnosticFailureKind) {
        if (active && !preparationFailed) {
            preparationFailed = true
            failureKind = kind
        }
    }

    @Synchronized
    override fun refreshTiming(stage: ForecastDiagnosticTiming, elapsedMillis: Long) {
        if (active) timingsMillis[stage] = elapsedMillis.coerceIn(0L, MAX_DIAGNOSTIC_DURATION_MS)
    }

    private fun increment(current: Int): Int = (current + 1).coerceAtMost(MAX_DIAGNOSTIC_COUNT)

    private fun clear() {
        sourceResults.clear()
        decoded.clear()
        sourceFailures.clear()
        observationIssueCounts.clear()
        weightCounts.clear()
        attemptedRuns = false
        runCount = 0
        overlapsCount = 0
        rainCount = 0
        observationCount = 0
        selectedObservationSource = null
        sampleCounts = emptyMap()
        preparationFailed = false
        m4CurrentStage = null
        failureKind = null
        runResults = null
        deliveredRunResults = null
        individualRunResults = null
        publicationHintCount = null
        timingsMillis.clear()
    }
}
