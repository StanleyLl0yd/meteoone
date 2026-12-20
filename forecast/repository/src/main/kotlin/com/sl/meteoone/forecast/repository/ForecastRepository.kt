package com.sl.meteoone.forecast.repository

import android.content.Context
import com.sl.meteoone.core.model.ForecastCoordinate
import com.sl.meteoone.core.model.ForecastProvider
import com.sl.meteoone.core.model.FusedForecast
import com.sl.meteoone.core.model.ModelFamily
import com.sl.meteoone.core.model.SourceForecast
import java.time.Instant
import kotlinx.coroutines.flow.Flow

interface ForecastRepository {
    fun observe(coordinate: ForecastCoordinate): Flow<ForecastCacheState?>

    suspend fun refresh(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        timeZoneId: String,
    ): ForecastRefreshResult

    /** Snapshot identity returned only after successful cache replacement. */
    suspend fun refreshWithReceipt(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        timeZoneId: String,
    ): ForecastRefreshReceipt = ForecastRefreshReceipt(refresh(coordinate, elevationMeters, timeZoneId))

    /** Best-effort historical maintenance, separate from the current snapshot publication. */
    suspend fun catchUpVerification(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        timeZoneId: String,
    ) {}

    /** Reads only already recorded, privacy-safe aggregate evidence. */
    suspend fun passiveReport(): String = "History attribution: unavailable\n"

    /**
     * Explicit opt-in diagnostic refresh. Returns only transient aggregate evidence, or null when
     * a repository does not support diagnostics. Nothing is persisted or uploaded.
     */
    suspend fun diagnose(
        coordinate: ForecastCoordinate,
        elevationMeters: Int?,
        timeZoneId: String,
    ): ForecastDiagnosticReport? = null

    companion object {
        fun android(context: Context): ForecastRepository =
            AndroidForecastRepositoryHolder.get(context.applicationContext)
    }
}

private object AndroidForecastRepositoryHolder {
    @Volatile
    private var instance: ForecastRepository? = null

    fun get(context: Context): ForecastRepository =
        instance ?: synchronized(this) {
            instance ?: createAndroidForecastRepository(context)
                .also { repository -> instance = repository }
        }
}

data class ForecastSourceIdentity(
    val provider: ForecastProvider,
    val modelFamily: ModelFamily,
)

data class ForecastCacheState(
    val forecast: FusedForecast,
    val freshness: ForecastFreshness,
    val sourceForecasts: List<SourceForecast> = emptyList(),
    val failedSources: List<ForecastSourceIdentity> = emptyList(),
    val publicationSequence: Long? = null,
    val publishedAt: Instant? = null,
    val preliminary: Boolean = false,
) {
    init {
        val successful = sourceForecasts.map { source ->
            ForecastSourceIdentity(source.origin.provider, source.origin.modelFamily)
        }
        require(successful.size == successful.toSet().size) {
            "Cached successful forecast source identities must be unique"
        }
        require(failedSources.size == failedSources.toSet().size) {
            "Cached failed forecast source identities must be unique"
        }
        require(successful.toSet().intersect(failedSources.toSet()).isEmpty()) {
            "Cached forecast source identity cannot be both successful and failed"
        }
    }

    val shouldRefresh: Boolean
        get() = preliminary || freshness != ForecastFreshness.FRESH
}

enum class ForecastFreshness {
    FRESH,
    STALE,
    EXPIRED,
}

data class ForecastRefreshReceipt(
    val outcome: ForecastRefreshResult,
    val generatedAt: Instant? = null,
    val foregroundTimingsMillis: Map<ForegroundRefreshStage, Long> = emptyMap(),
    val foregroundEvidenceBusy: Boolean = false,
    val publicationSequence: Long? = null,
    val hadUsableCache: Boolean? = null,
)

enum class ForegroundRefreshStage { LOCK_WAIT, LOCAL_EVIDENCE, FORECAST_ACQUISITION, FUSION, CACHE_WRITE, FIRST_USABLE_PUBLICATION }

sealed interface ForecastRefreshResult {
    data object Updated : ForecastRefreshResult

    data object UpdatedWithDegradation : ForecastRefreshResult

    data object Unavailable : ForecastRefreshResult

    data object Failed : ForecastRefreshResult
}
