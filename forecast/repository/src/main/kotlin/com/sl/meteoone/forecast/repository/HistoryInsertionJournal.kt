package com.sl.meteoone.forecast.repository

import android.content.SharedPreferences
import java.time.Instant

internal enum class HistoryInsertionPath { DELIVERY, AUTOMATIC, DIAGNOSTIC }
internal enum class AutomaticHistoryResult { INSERTED, NO_NEW_RUNS, BUSY, FAILED, CANCELLED }

internal class AutomaticHistoryAttempt(val at: Instant) {
    var before: Int? = null
        private set
    var after: Int? = null
        private set
    var inserted = 0
        private set
    var result = AutomaticHistoryResult.FAILED

    fun recordCount(count: Int) {
        if (before == null) before = count
        after = count
    }

    fun recordInserted(count: Int) {
        inserted += count
        if (count > 0) after = null
    }

    fun sanitizedText(): String =
        "UTC=$at windowBefore=${before ?: "unknown"} windowAfter=${after ?: "unknown"} inserted=$inserted result=${result.name}"
}

/** Persists counts and one recent sanitized attempt, never target or run identities. */
internal class HistoryInsertionJournal(private val preferences: SharedPreferences) {
    @Synchronized
    fun record(path: HistoryInsertionPath, inserted: Int) {
        if (inserted <= 0) return
        val key = path.name
        val count = preferences.getLong(key, 0)
        preferences.edit().putLong(key, count + inserted).apply()
    }

    @Synchronized
    fun finish(attempt: AutomaticHistoryAttempt) {
        preferences.edit().putString("lastAutomatic", attempt.sanitizedText()).apply()
    }

    @Synchronized
    fun report(): String = buildString {
        appendLine("M4 actual inserted runs since attribution enabled")
        HistoryInsertionPath.entries.forEach { path ->
            appendLine("M4 ${path.name}: ${preferences.getLong(path.name, 0)}")
        }
        appendLine("M4 last automatic: ${preferences.getString("lastAutomatic", null) ?: "not_attempted"}")
    }
}
