package com.sl.meteoone

import java.time.Instant

internal data class ForegroundRefreshTiming(
    val repositoryMillis: Long,
    val snapshotObservedMillis: Long,
    val snapshotComposedMillis: Long,
) {
    fun sanitizedText(): String = buildString {
        appendLine("Previous manual forecast refresh (not diagnostic refresh)")
        appendLine("Timing FOREGROUND_REPOSITORY: $repositoryMillis ms")
        appendLine("Timing FOREGROUND_SNAPSHOT_OBSERVED: $snapshotObservedMillis ms")
        appendLine("Timing FOREGROUND_SNAPSHOT_COMPOSED: $snapshotComposedMillis ms")
    }
}

/** Main-thread, process-local measurement of one explicit foreground refresh. */
internal class ForegroundRefreshTracker(
    private val nowNanos: () -> Long = System::nanoTime,
) {
    private data class Pending(
        val baseline: Instant?,
        val started: Long,
        var repositoryMillis: Long? = null,
        var observedGeneration: Instant? = null,
        var observedMillis: Long? = null,
        var composedMillis: Long? = null,
    )

    private var pending: Pending? = null

    fun start(baseline: Instant?) {
        pending = Pending(baseline, nowNanos())
    }

    fun cancel() {
        pending = null
    }

    fun repositoryFinished(success: Boolean): ForegroundRefreshTiming? {
        if (!success) {
            cancel()
            return null
        }
        val state = pending ?: return null
        if (state.repositoryMillis == null) state.repositoryMillis = elapsed(state)
        return complete(state)
    }

    fun snapshotObserved(generation: Instant): ForegroundRefreshTiming? {
        val state = pending ?: return null
        if (generation == state.baseline || state.observedGeneration != null) return null
        state.observedGeneration = generation
        state.observedMillis = elapsed(state)
        return complete(state)
    }

    fun snapshotComposed(generation: Instant): ForegroundRefreshTiming? {
        val state = pending ?: return null
        if (generation != state.observedGeneration) return null
        if (state.composedMillis == null) state.composedMillis = elapsed(state)
        return complete(state)
    }

    private fun elapsed(state: Pending): Long =
        ((nowNanos() - state.started) / 1_000_000L).coerceIn(0L, 3_600_000L)

    private fun complete(state: Pending): ForegroundRefreshTiming? {
        val repository = state.repositoryMillis ?: return null
        val observed = state.observedMillis ?: return null
        val composed = state.composedMillis ?: return null
        cancel()
        return ForegroundRefreshTiming(repository, observed, composed)
    }
}
