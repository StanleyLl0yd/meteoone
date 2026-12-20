package com.sl.meteoone

import java.time.Instant
import com.sl.meteoone.forecast.repository.ForegroundRefreshStage

internal data class ForegroundRefreshTiming(
    val repositoryMillis: Long,
    val snapshotObservedMillis: Long,
    val snapshotComposedMillis: Long,
    val stages: Map<ForegroundRefreshStage, Long> = emptyMap(),
    val evidenceBusy: Boolean = false,
    val firstUsableComposedMillis: Long? = null,
    val hadUsableCache: Boolean = false,
) {
    fun sanitizedText(): String = buildString {
        appendLine("Previous manual forecast refresh (not diagnostic refresh)")
        appendLine("Timing FOREGROUND_REPOSITORY: $repositoryMillis ms")
        appendLine("Timing FOREGROUND_SNAPSHOT_OBSERVED: $snapshotObservedMillis ms")
        appendLine("Timing FOREGROUND_SNAPSHOT_COMPOSED: $snapshotComposedMillis ms")
        firstUsableComposedMillis?.let { appendLine("Timing FOREGROUND_FIRST_USABLE_COMPOSED: $it ms hadUsableCache=$hadUsableCache") }
        if (evidenceBusy) appendLine("Foreground local evidence: SKIPPED_MAINTENANCE_BUSY")
        ForegroundRefreshStage.entries.forEach { stage ->
            stages[stage]?.let { appendLine("Timing FOREGROUND_${stage.name}: ${it.coerceIn(0L, 3_600_000L)} ms") }
        }
    }
}

/** Main-thread, process-local measurement of one explicit foreground refresh. */
internal class ForegroundRefreshTracker(
    private val nowNanos: () -> Long = System::nanoTime,
) {
    private data class Identity(val generation: Instant, val sequence: Long?)

    private data class Pending(
        val baseline: Instant?,
        val started: Long,
        var repositoryMillis: Long? = null,
        var committedGeneration: Identity? = null,
        var hadUsableCache: Boolean = false,
        var stages: Map<ForegroundRefreshStage, Long> = emptyMap(),
        var evidenceBusy: Boolean = false,
        val observations: MutableMap<Identity, Observation> = linkedMapOf(),
    )

    private data class Observation(val observedMillis: Long, var composedMillis: Long? = null)

    private var pending: Pending? = null

    fun start(baseline: Instant?, hadUsableCache: Boolean = baseline != null) {
        pending = Pending(baseline, nowNanos(), hadUsableCache = hadUsableCache)
    }

    fun cancel() {
        pending = null
    }

    fun repositoryFinished(
        generation: Instant?,
        stages: Map<ForegroundRefreshStage, Long> = emptyMap(),
        evidenceBusy: Boolean = false,
        publicationSequence: Long? = null,
        hadUsableCache: Boolean? = null,
    ): ForegroundRefreshTiming? {
        val state = pending ?: return null
        if (generation == null || generation == state.baseline) {
            cancel()
            return null
        }
        state.repositoryMillis = elapsed(state)
        state.committedGeneration = Identity(generation, publicationSequence)
        state.stages = stages.toMap()
        state.evidenceBusy = evidenceBusy
        hadUsableCache?.let { state.hadUsableCache = it }
        state.observations.keys.removeAll { it.generation != generation }
        return complete(state)
    }

    fun snapshotObserved(generation: Instant, sequence: Long? = null): ForegroundRefreshTiming? {
        val state = pending ?: return null
        val identity = Identity(generation, sequence)
        if (generation == state.baseline || identity in state.observations) return null
        if (state.committedGeneration?.let { it != identity } == true) return null
        if (state.observations.size >= 8) {
            state.observations.remove(state.observations.keys.first())
        }
        state.observations[identity] = Observation(elapsed(state))
        return complete(state)
    }

    fun snapshotComposed(generation: Instant, sequence: Long? = null): ForegroundRefreshTiming? {
        val state = pending ?: return null
        val observation = state.observations[Identity(generation, sequence)] ?: return null
        if (observation.composedMillis == null) observation.composedMillis = elapsed(state)
        return complete(state)
    }

    private fun elapsed(state: Pending): Long =
        ((nowNanos() - state.started) / 1_000_000L).coerceIn(0L, 3_600_000L)

    private fun complete(state: Pending): ForegroundRefreshTiming? {
        val repository = state.repositoryMillis ?: return null
        val observed = state.observations[state.committedGeneration] ?: return null
        val composed = observed.composedMillis ?: return null
        cancel()
        return ForegroundRefreshTiming(repository, observed.observedMillis, composed, state.stages, state.evidenceBusy,
            state.observations.filterKeys { it.generation == state.committedGeneration?.generation }.values.mapNotNull { it.composedMillis }.minOrNull(), state.hadUsableCache)
    }
}
