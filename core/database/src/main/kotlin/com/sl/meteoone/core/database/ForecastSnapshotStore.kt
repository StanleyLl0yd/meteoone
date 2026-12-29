package com.sl.meteoone.core.database

import android.content.Context
import androidx.room.Room
import com.sl.meteoone.core.model.ForecastCoordinate
import com.sl.meteoone.core.model.ForecastProvider
import com.sl.meteoone.core.model.FusedForecast
import com.sl.meteoone.core.model.ModelFamily
import com.sl.meteoone.core.model.SourceForecast
import kotlinx.coroutines.flow.Flow
import java.time.Instant
import java.time.Duration
import java.util.UUID

data class StoredForecastSourceIdentity(
    val provider: ForecastProvider,
    val modelFamily: ModelFamily,
)

data class StoredForecastSnapshot(
    val forecast: FusedForecast,
    val sourceForecasts: List<SourceForecast>,
    val failedSources: List<StoredForecastSourceIdentity>,
    val publication: StoredForecastPublication? = null,
)

data class StoredForecastPublication(val sequence: Long, val publishedAt: Instant, val preliminary: Boolean)

/**
 * Persistent local source for canonical fused forecast snapshots and their model-comparison evidence.
 *
 * Callers may address persistence only with the privacy-reduced [ForecastCoordinate]. Raw device
 * coordinates never cross this API.
 */
interface ForecastSnapshotStore {
    fun observe(coordinate: ForecastCoordinate): Flow<StoredForecastSnapshot?>

    suspend fun read(coordinate: ForecastCoordinate): StoredForecastSnapshot?

    suspend fun publish(
        coordinate: ForecastCoordinate,
        forecast: FusedForecast,
        sourceForecasts: List<SourceForecast>,
        failedSources: List<StoredForecastSourceIdentity>,
        publishedAt: Instant,
        preliminary: Boolean,
    ): StoredForecastPublication? {
        check(!preliminary) { "Store does not support preliminary publication" }
        replace(coordinate, forecast, sourceForecasts, failedSources)
        return null
    }

    val supportsPublications: Boolean get() = false

    suspend fun readPublished(coordinate: ForecastCoordinate): List<StoredForecastSnapshot> = emptyList()

    suspend fun replace(
        coordinate: ForecastCoordinate,
        forecast: FusedForecast,
        sourceForecasts: List<SourceForecast> = emptyList(),
        failedSources: List<StoredForecastSourceIdentity> = emptyList(),
    )
}

/** Android composition entry point for the Room-backed forecast store. */
object ForecastSnapshotDatabase {
    private const val DATABASE_NAME = "meteoone.db"

    @Volatile
    private var instance: MeteoOneDatabase? = null

    fun open(context: Context): ForecastSnapshotStore =
        RoomForecastSnapshotStore(database(context).forecastSnapshotDao())

    fun openVerificationHistory(context: Context): ForecastVerificationHistoryStore =
        RoomForecastVerificationHistoryStore(database(context).forecastVerificationHistoryDao())

    fun openVerificationObservations(context: Context): VerificationObservationStore =
        RoomVerificationObservationStore(database(context).verificationObservationDao())

    internal fun database(context: Context): MeteoOneDatabase =
        instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext,
                MeteoOneDatabase::class.java,
                DATABASE_NAME,
            ).addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)
                .build()
                .also { database ->
                    instance = database
                }
        }
}

internal class RoomForecastSnapshotStore(
    private val dao: ForecastSnapshotDao,
) : ForecastSnapshotStore {
    override fun observe(coordinate: ForecastCoordinate): Flow<StoredForecastSnapshot?> =
        dao.observeSnapshot(coordinate.toPersistedKey().encoded)
            .mapSnapshotRows()

    override suspend fun read(coordinate: ForecastCoordinate): StoredForecastSnapshot? =
        dao.readSnapshot(coordinate.toPersistedKey().encoded)?.toModel()

    override val supportsPublications: Boolean get() = true

    override suspend fun readPublished(coordinate: ForecastCoordinate): List<StoredForecastSnapshot> =
        dao.readPublished(coordinate.toPersistedKey().encoded).map { it.toModel() }

    override suspend fun publish(
        coordinate: ForecastCoordinate,
        forecast: FusedForecast,
        sourceForecasts: List<SourceForecast>,
        failedSources: List<StoredForecastSourceIdentity>,
        publishedAt: Instant,
        preliminary: Boolean,
    ): StoredForecastPublication {
        val targetKey = coordinate.toPersistedKey().encoded
        val snapshotKey = "$targetKey:${UUID.randomUUID()}"
        val rows = forecast.toPersistedRows(coordinate, sourceForecasts, failedSources, snapshotKey)
        val publication = ForecastPublicationEntity(
            snapshotKey = snapshotKey,
            targetKey = targetKey,
            publishedAtEpochSecond = publishedAt.epochSecond,
            publishedAtNano = publishedAt.nano,
            preliminary = preliminary,
        )
        val sequence = dao.publishSnapshot(
            rows.snapshot, rows.hourly, rows.sources, rows.sourceHourly, rows.failedSources,
            publication, publishedAt.minus(Duration.ofDays(180)).epochSecond,
        )
        return StoredForecastPublication(sequence, publishedAt, preliminary)
    }

    override suspend fun replace(
        coordinate: ForecastCoordinate,
        forecast: FusedForecast,
        sourceForecasts: List<SourceForecast>,
        failedSources: List<StoredForecastSourceIdentity>,
    ) {
        val rows = forecast.toPersistedRows(
            coordinate = coordinate,
            sourceForecasts = sourceForecasts,
            failedSources = failedSources,
        )
        dao.replaceSnapshot(
            snapshot = rows.snapshot,
            hourly = rows.hourly,
            sources = rows.sources,
            sourceHourly = rows.sourceHourly,
            failedSources = rows.failedSources,
        )
    }
}
