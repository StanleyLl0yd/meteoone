package com.sl.meteoone.forecast.repository

import com.sl.meteoone.core.model.ForecastProvider
import com.sl.meteoone.core.model.ModelFamily
import com.sl.meteoone.forecast.domain.ForecastDiagnosticFallbackReason
import com.sl.meteoone.forecast.domain.ForecastDiagnosticFailure
import com.sl.meteoone.forecast.domain.ForecastDiagnosticFailureReason
import com.sl.meteoone.forecast.domain.ForecastDiagnosticStage
import com.sl.meteoone.forecast.domain.ForecastDiagnosticTiming
import com.sl.meteoone.forecast.domain.ForecastWeightParameter
import com.sl.meteoone.forecast.domain.ForecastObservationSource
import com.sl.meteoone.forecast.domain.M4DiagnosticStage
import com.sl.meteoone.forecast.domain.M4DiagnosticFailureKind
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ForecastDiagnosticRecorderTest {
    private val now = Instant.parse("2026-10-14T08:00:00Z")

    @Test
    fun foregroundTimingsAreSeparateFromExplicitDiagnostics() {
        val recorder = RefreshDiagnosticRecorder()
        recorder.startForeground()
        val transient = ForecastDiagnosticFailure(ForecastDiagnosticStage.FORECAST_DOWNLOAD, ForecastDiagnosticFailureReason.HTTP_STATUS, 404)
        recorder.sourceFailure(ForecastProvider.OPEN_METEO, ModelFamily.NOAA_GFS, transient)
        recorder.sourceTiming(ForecastProvider.OPEN_METEO, ModelFamily.NOAA_GFS, true, 250, 300)
        recorder.sourceHorizonResult(ForecastProvider.OPEN_METEO, ModelFamily.NOAA_GFS, true)
        val timeout = ForecastDiagnosticFailure(ForecastDiagnosticStage.FORECAST_DOWNLOAD, ForecastDiagnosticFailureReason.IO_TIMEOUT_OR_INTERRUPTED)
        recorder.sourceFailure(ForecastProvider.DWD_OPEN_DATA, ModelFamily.DWD_ICON, timeout)
        recorder.sourceFailure(ForecastProvider.DWD_OPEN_DATA, ModelFamily.DWD_ICON, transient)
        recorder.sourceTiming(ForecastProvider.DWD_OPEN_DATA, ModelFamily.DWD_ICON, false, 900, 1200)
        recorder.sourceHorizonResult(ForecastProvider.DWD_OPEN_DATA, ModelFamily.DWD_ICON, false)
        recorder.sourceTiming(ForecastProvider.ECMWF_OPEN_DATA, ModelFamily.ECMWF_IFS, true, 500, 1700)
        recorder.sourceFailure(ForecastProvider.ECMWF_OPEN_DATA, ModelFamily.ECMWF_IFS,
            ForecastDiagnosticFailure(ForecastDiagnosticStage.HORIZON_SELECTION, ForecastDiagnosticFailureReason.OUTSIDE_HORIZON))
        recorder.sourceHorizonResult(ForecastProvider.ECMWF_OPEN_DATA, ModelFamily.ECMWF_IFS, false)
        recorder.finishForeground()
        val passive = recorder.foregroundSourceText()
        assertTrue(passive.contains("OPEN_METEO/NOAA_GFS success=true elapsedMs=250 completionMs=300"))
        assertTrue(passive.contains("DWD_OPEN_DATA/DWD_ICON success=false elapsedMs=900 completionMs=1200 horizonUsable=false firstFailure: stage=FORECAST_DOWNLOAD reason=IO_TIMEOUT_OR_INTERRUPTED"))
        assertTrue(passive.contains("ECMWF_OPEN_DATA/ECMWF_IFS success=true elapsedMs=500 completionMs=1700 horizonUsable=false firstFailure: stage=HORIZON_SELECTION reason=OUTSIDE_HORIZON"))
        assertFalse(passive.contains("httpStatus=404"))
        recorder.start()
        recorder.sourceTiming(ForecastProvider.ECMWF_OPEN_DATA, ModelFamily.ECMWF_IFS, true, 1, 1)
        recorder.finish(ForecastRefreshResult.Updated, now)
        assertEquals(passive, recorder.foregroundSourceText())
        recorder.startForeground()
        recorder.sourceFailure(ForecastProvider.DWD_OPEN_DATA, ModelFamily.DWD_ICON, transient)
        recorder.discardForeground()
        assertEquals(passive, recorder.foregroundSourceText())
        recorder.startForeground()
        recorder.sourceTiming(ForecastProvider.DWD_OPEN_DATA, ModelFamily.DWD_ICON, false, 1, 1)
        recorder.finishForeground()
        assertFalse(recorder.foregroundSourceText().contains("firstFailure"))
        assertFalse(recorder.foregroundSourceText().contains("horizonUsable"))
    }

    @Test
    fun automaticAttemptDoesNotInferInsertionsFromCountGrowth() {
        val attempt = AutomaticHistoryAttempt(now)
        attempt.recordCount(20)
        attempt.recordCount(22)
        assertEquals(0, attempt.inserted)
        attempt.recordInserted(3)
        assertEquals(null, attempt.after)
        attempt.recordCount(21)
        attempt.result = AutomaticHistoryResult.INSERTED
        assertTrue(attempt.sanitizedText().contains("windowBefore=20 windowAfter=21 inserted=3 result=INSERTED"))
    }

    @Test
    fun wis2EvidenceUsesSeparateCountersAndSanitizedSourceLabel() {
        val recorder = RefreshDiagnosticRecorder()
        recorder.start()
        recorder.m4ObservationSource(ForecastObservationSource.WIS2)
        recorder.m4PrecipitationObservations(3, 1)
        recorder.m4Evidence(12, mapOf(ForecastWeightParameter.TEMPERATURE to 5))
        recorder.m4ObservationIssue(ForecastDiagnosticFailure(
            ForecastDiagnosticStage.WIS2_ACQUISITION, ForecastDiagnosticFailureReason.NO_USABLE_OBSERVATIONS,
        ))
        val report = recorder.finish(ForecastRefreshResult.Updated, now)
        assertEquals(0, report.ghcnhObservations)
        assertEquals(12, report.wis2Observations)
        assertEquals(ForecastObservationSource.WIS2, report.selectedObservationSource)
        val text = report.sanitizedText("0.4.10", "arm64-v8a")
        assertTrue(text.contains("M4 WIS2 observations: 12"))
        assertTrue(text.contains("M4 GHCNh precipitation intervals: 3"))
        assertTrue(text.contains("M4 observation source: WIS2"))
        assertTrue(text.contains("M4 WIS2 issue: stage=WIS2_ACQUISITION"))
        recorder.start()
        val next = recorder.finish(ForecastRefreshResult.Unavailable, now)
        assertEquals(0, next.wis2Observations)
        assertEquals(0, next.officialRainOverlaps)
        assertEquals(0, next.precipitationObservationCount)
        assertEquals(null, next.selectedObservationSource)
    }

    @Test
    fun noBackgroundCollectionAndResetOnRestart() {
        val recorder = RefreshDiagnosticRecorder()
        recorder.sourceResult(ForecastProvider.NOAA_NOMADS, ModelFamily.NOAA_GFS, true)
        recorder.nativeDecodeSucceeded(ForecastProvider.NOAA_NOMADS)
        recorder.start()
        val first = recorder.finish(ForecastRefreshResult.Unavailable, now)
        assertTrue(first.sources.isEmpty())
        assertTrue(first.sanitizedText("0.4.0", "arm64-v8a").contains("not_evaluated"))

        recorder.start()
        recorder.sourceResult(ForecastProvider.NOAA_NOMADS, ModelFamily.NOAA_GFS, true)
        recorder.nativeDecodeSucceeded(ForecastProvider.NOAA_NOMADS)
        recorder.discard()
        recorder.start()
        val afterDiscard = recorder.finish(ForecastRefreshResult.Failed, now)
        assertTrue(afterDiscard.sources.isEmpty())

        val afterRestart = RefreshDiagnosticRecorder()
        afterRestart.start()
        assertTrue(afterRestart.finish(ForecastRefreshResult.Unavailable, now).sources.isEmpty())
    }

    @Test
    fun aggregateReportCapturesPartialFailureAndWeightFallback() {
        val recorder = RefreshDiagnosticRecorder()
        recorder.start()
        recorder.sourceResult(ForecastProvider.NOAA_NOMADS, ModelFamily.NOAA_GFS, true)
        recorder.nativeDecodeSucceeded(ForecastProvider.NOAA_NOMADS)
        recorder.sourceResult(ForecastProvider.DWD_OPEN_DATA, ModelFamily.DWD_ICON, false)
        recorder.sourceResult(ForecastProvider.OPEN_METEO, ModelFamily.DWD_ICON, true)
        recorder.m4RunAcquisition(true)
        recorder.m4StoredRuns(15)
        recorder.m4Evidence(200, mapOf(ForecastWeightParameter.TEMPERATURE to 76))
        recorder.weightDecision(
            ForecastWeightParameter.TEMPERATURE, measured = false,
            fallback = ForecastDiagnosticFallbackReason.SPARSE_EVIDENCE,
        )
        recorder.weightDecision(ForecastWeightParameter.TEMPERATURE, measured = true, fallback = null)
        val report = recorder.finish(ForecastRefreshResult.UpdatedWithDegradation, now)
        assertEquals(3, report.sources.size)
        assertTrue(report.sources[0].officialGribSelected)
        assertFalse(report.sources[1].officialGribSelected)
        assertFalse(report.sources[2].officialGribSelected)
        assertEquals(15, report.storedRuns)
        assertEquals(200, report.ghcnhObservations)
        assertEquals(76, report.samples.getValue(ForecastWeightParameter.TEMPERATURE))
        assertEquals(2, report.weights.size)
        assertEquals(ForecastDiagnosticFallbackReason.SPARSE_EVIDENCE, report.weights.first().fallback)
    }

    @Test
    fun sanitizedTextRejectsUntrustedMetadataAndPrivateState() {
        val recorder = RefreshDiagnosticRecorder()
        recorder.start()
        recorder.sourceResult(ForecastProvider.NOAA_NOMADS, ModelFamily.NOAA_GFS, true)
        recorder.m4Evidence(10, mapOf(ForecastWeightParameter.WIND to 5))
        val report = recorder.finish(ForecastRefreshResult.Updated, now)
        val text = report.sanitizedText(
            version = "0.4.0\nhttps://example.test/?lat=59.900001",
            abi = "arm64-v8a\nstation=RSM00026063",
        )
        assertTrue(text.contains("Version: unknown"))
        assertTrue(text.contains("ABI: unknown"))
        assertFalse(text.contains("59.900001"))
        assertFalse(text.contains("RSM00026063"))
        assertFalse(text.contains("https://"))
    }

    @Test
    fun failureCategoriesAreOptInBoundedAndPreserveMostSpecificStage() {
        val recorder = RefreshDiagnosticRecorder()
        val failure = ForecastDiagnosticFailure(ForecastDiagnosticStage.ECMWF_INDEX_DOWNLOAD, ForecastDiagnosticFailureReason.HTTP_STATUS, 404)
        val observation = ForecastDiagnosticFailure(ForecastDiagnosticStage.GHCNH_YEAR_PARSE, ForecastDiagnosticFailureReason.INVALID_DATA)
        recorder.m4ObservationIssue(observation)
        recorder.sourceFailure(ForecastProvider.ECMWF_OPEN_DATA, ModelFamily.ECMWF_IFS, failure)
        recorder.start()
        recorder.sourceFailure(ForecastProvider.ECMWF_OPEN_DATA, ModelFamily.ECMWF_IFS, failure)
        recorder.sourceFailure(ForecastProvider.ECMWF_OPEN_DATA, ModelFamily.ECMWF_IFS,
            ForecastDiagnosticFailure(ForecastDiagnosticStage.SOURCE_EXECUTION, ForecastDiagnosticFailureReason.UNEXPECTED))
        recorder.sourceResult(ForecastProvider.ECMWF_OPEN_DATA, ModelFamily.ECMWF_IFS, false)
        repeat(10_001) { recorder.m4ObservationIssue(observation) }
        val report = recorder.finish(ForecastRefreshResult.UpdatedWithDegradation, now)
        assertEquals(failure, report.sources.single().failure)
        assertEquals(mapOf(observation to 10_000), report.observationIssues)
        val text = report.sanitizedText("0.4.2", "arm64-v8a")
        assertTrue(text.contains("stage=ECMWF_INDEX_DOWNLOAD reason=HTTP_STATUS httpStatus=404"))
        assertTrue(text.contains("M4 GHCNh issue: stage=GHCNH_YEAR_PARSE reason=INVALID_DATA count=10000"))
        assertFalse(text.contains("SOURCE_EXECUTION"))
        recorder.start()
        val next = recorder.finish(ForecastRefreshResult.Unavailable, now)
        assertTrue(next.sources.isEmpty())
        assertTrue(next.observationIssues.isEmpty())
    }

    @Test
    fun timingsAreOptInBoundedAndClearedBetweenRefreshes() {
        val recorder = RefreshDiagnosticRecorder()
        recorder.refreshTiming(ForecastDiagnosticTiming.REFRESH_TOTAL, 250)
        recorder.start()
        recorder.refreshTiming(ForecastDiagnosticTiming.M4_PREPARATION, 1100)
        recorder.refreshTiming(ForecastDiagnosticTiming.FORECAST_ACQUISITION, Long.MAX_VALUE)
        val report = recorder.finish(ForecastRefreshResult.Updated, now)
        assertEquals(
            mapOf(
                ForecastDiagnosticTiming.M4_PREPARATION to 1100L,
                ForecastDiagnosticTiming.FORECAST_ACQUISITION to 3_600_000L,
            ),
            report.timingsMillis,
        )
        assertTrue(report.sanitizedText("0.4.4", "arm64-v8a").contains("Timing M4_PREPARATION: 1100 ms"))
        recorder.start()
        assertTrue(recorder.finish(ForecastRefreshResult.Unavailable, now).timingsMillis.isEmpty())
    }

    @Test
    fun m4StageAndKindAreOptInBoundedAndReset() {
        val recorder = RefreshDiagnosticRecorder()
        recorder.m4Stage(M4DiagnosticStage.OBSERVATION_ARCHIVE)
        recorder.m4Failure(M4DiagnosticFailureKind.IO)
        recorder.start()
        recorder.m4RunResults(Int.MAX_VALUE, -1, 2, Int.MAX_VALUE)
        recorder.m4Stage(M4DiagnosticStage.HISTORY_ARCHIVE)
        recorder.m4Failure(M4DiagnosticFailureKind.INVALID_STATE)
        recorder.m4Stage(M4DiagnosticStage.OBSERVATION_ARCHIVE)
        recorder.m4Failure(M4DiagnosticFailureKind.IO)
        val report = recorder.finish(ForecastRefreshResult.Updated, now)
        assertEquals(ForecastM4RunResults(10_000, 0, 2, 10_000), report.m4RunResults)
        assertEquals(M4DiagnosticStage.HISTORY_ARCHIVE, report.m4FailureStage)
        assertEquals(M4DiagnosticFailureKind.INVALID_STATE, report.m4FailureKind)
        assertTrue(report.sanitizedText("0.4.5", "arm64-v8a")
            .contains("M4 failure: stage=HISTORY_ARCHIVE kind=INVALID_STATE"))
        recorder.start()
        val next = recorder.finish(ForecastRefreshResult.Updated, now)
        assertFalse(next.m4Failed)
        assertEquals(null, next.m4FailureStage)
        assertEquals(null, next.m4FailureKind)
        assertEquals(null, next.m4RunResults)
    }

    @Test
    fun countersBoundedAndNotInferredFromSourceLabels() {
        val recorder = RefreshDiagnosticRecorder()
        recorder.start()
        recorder.sourceResult(ForecastProvider.ECMWF_OPEN_DATA, ModelFamily.ECMWF_IFS, true)
        recorder.m4StoredRuns(Int.MAX_VALUE)
        recorder.m4Evidence(Int.MAX_VALUE, mapOf(ForecastWeightParameter.PRESSURE to Int.MAX_VALUE))
        val report = recorder.finish(ForecastRefreshResult.Updated, now)
        assertFalse(report.sources.single().officialGribSelected)
        assertEquals(0, report.sources.single().nativeDecodeSuccesses)
        assertEquals(10_000, report.storedRuns)
        assertEquals(10_000, report.ghcnhObservations)
        assertEquals(10_000, report.samples.getValue(ForecastWeightParameter.PRESSURE))
    }
}
