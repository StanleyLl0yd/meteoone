package com.sl.meteoone

import java.time.Instant
import com.sl.meteoone.forecast.repository.ForegroundRefreshStage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class ForegroundRefreshTrackerTest {
    private val old = Instant.parse("2026-12-13T12:00:00Z")
    private val fresh = old.plusSeconds(60)
    private var millis = 100L
    private val tracker = ForegroundRefreshTracker { millis * 1_000_000L }

    @Test
    fun receiptEstablishesCacheConditionWhenRefreshStartsBeforeInitialRead() {
        tracker.start(null)
        millis += 200
        tracker.snapshotObserved(old, 1)
        tracker.snapshotComposed(old, 1)
        millis += 200
        tracker.snapshotObserved(fresh, 2)
        tracker.snapshotComposed(fresh, 2)
        val timing = requireNotNull(tracker.repositoryFinished(fresh, publicationSequence = 2, hadUsableCache = true))
        assertEquals(true, timing.hadUsableCache)
        assertEquals(400L, timing.firstUsableComposedMillis)
    }

    @Test
    fun finalCompositionIsNotConfusedWithPreliminaryPublication() {
        tracker.start(null)
        millis += 500
        tracker.snapshotObserved(fresh, 1)
        tracker.snapshotComposed(fresh, 1)
        millis += 500
        tracker.repositoryFinished(fresh, publicationSequence = 2)
        assertNull(tracker.snapshotComposed(fresh, 1))
        millis += 30
        tracker.snapshotObserved(fresh, 2)
        val result = requireNotNull(tracker.snapshotComposed(fresh, 2))
        assertEquals(500L, result.firstUsableComposedMillis)
        assertEquals(1030L, result.snapshotComposedMillis)
    }

    @Test
    fun measuresRepositoryObservationAndCompositionSeparately() {
        tracker.start(old)
        millis += 2800
        assertNull(tracker.repositoryFinished(fresh))
        assertNull(tracker.snapshotObserved(old))
        assertNull(tracker.snapshotComposed(old))
        millis += 2200
        assertNull(tracker.snapshotObserved(fresh))
        millis += 100
        assertEquals(ForegroundRefreshTiming(2800, 5000, 5100, firstUsableComposedMillis = 5100, hadUsableCache = true), tracker.snapshotComposed(fresh))
        assertNull(tracker.snapshotComposed(fresh))
    }

    @Test
    fun acceptsObservationAndCompositionBeforeRepositoryReturns() {
        tracker.start(old)
        millis += 1000
        assertNull(tracker.snapshotObserved(fresh))
        millis += 100
        assertNull(tracker.snapshotComposed(fresh))
        millis += 200
        assertEquals(ForegroundRefreshTiming(1300, 1000, 1100, firstUsableComposedMillis = 1100, hadUsableCache = true), tracker.repositoryFinished(fresh))
    }

    @Test
    fun emptyCacheAndUnrelatedComposition() {
        tracker.start(null)
        assertNull(tracker.snapshotComposed(old))
        millis += 200
        assertNull(tracker.snapshotObserved(fresh))
        assertNull(tracker.snapshotComposed(old))
        millis += 100
        assertNull(tracker.repositoryFinished(fresh))
        millis += 100
        assertEquals(ForegroundRefreshTiming(300, 200, 400, firstUsableComposedMillis = 400), tracker.snapshotComposed(fresh))
    }

    @Test
    fun failedOrAbandonedRefreshCannotProduceAReport() {
        tracker.start(old)
        tracker.snapshotObserved(fresh)
        assertNull(tracker.repositoryFinished(null))
        assertNull(tracker.snapshotComposed(fresh))
        tracker.start(old)
        tracker.repositoryFinished(fresh)
        tracker.cancel()
        assertNull(tracker.snapshotObserved(fresh))
        assertNull(tracker.snapshotComposed(fresh))
    }

    @Test
    fun precedingRefreshEmissionCannotBeAttributedToCurrentReceipt() {
        val unrelated = old.plusSeconds(30)
        tracker.start(old)
        millis += 100
        assertNull(tracker.snapshotObserved(unrelated))
        assertNull(tracker.snapshotComposed(unrelated))
        millis += 200
        assertNull(tracker.repositoryFinished(fresh))
        assertNull(tracker.snapshotComposed(unrelated))
        millis += 50
        assertNull(tracker.snapshotObserved(fresh))
        millis += 100
        assertEquals(ForegroundRefreshTiming(300, 350, 450, firstUsableComposedMillis = 450, hadUsableCache = true), tracker.snapshotComposed(fresh))
    }

    @Test
    fun repeatedGenerationIsNotTreatedAsNewSnapshot() {
        tracker.start(old)
        assertNull(tracker.repositoryFinished(old))
        assertNull(tracker.snapshotObserved(fresh))
        assertNull(tracker.snapshotComposed(fresh))
    }

    @Test
    fun sameOperationStageTimingsAreRetainedOnlyForMatchedCommittedGeneration() {
        val stages = mutableMapOf(ForegroundRefreshStage.FORECAST_ACQUISITION to 2100L)
        tracker.start(old)
        millis += 2200
        assertNull(tracker.repositoryFinished(fresh, stages, evidenceBusy = true))
        stages[ForegroundRefreshStage.FORECAST_ACQUISITION] = 9999L
        millis += 10
        assertNull(tracker.snapshotObserved(fresh))
        millis += 5
        val timing = requireNotNull(tracker.snapshotComposed(fresh))
        assertEquals(mapOf(ForegroundRefreshStage.FORECAST_ACQUISITION to 2100L), timing.stages)
        assertFalse(timing.sanitizedText().contains("9999"))
        assertEquals(true, timing.evidenceBusy)
        assertEquals(true, timing.sanitizedText().contains("Foreground local evidence: SKIPPED_MAINTENANCE_BUSY"))
        assertEquals(true, timing.sanitizedText().contains("Timing FOREGROUND_FORECAST_ACQUISITION: 2100 ms"))
    }

    @Test
    fun exportedTextContainsOnlyDurationsNotGenerationIdentity() {
        val text = ForegroundRefreshTiming(2800, 5000, 5100).sanitizedText()
        assertFalse(text.contains("2026"))
        assertEquals(
            "Previous manual forecast refresh (not diagnostic refresh)\n" +
                "Timing FOREGROUND_REPOSITORY: 2800 ms\n" +
                "Timing FOREGROUND_SNAPSHOT_OBSERVED: 5000 ms\n" +
                "Timing FOREGROUND_SNAPSHOT_COMPOSED: 5100 ms\n",
            text,
        )
    }
}
