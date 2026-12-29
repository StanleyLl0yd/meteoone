package com.sl.meteoone.core.database

import android.content.Context
import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.core.app.ApplicationProvider
import androidx.test.platform.app.InstrumentationRegistry
import com.sl.meteoone.core.model.ForecastCoordinate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MeteoOneDatabaseMigrationTest {
    private val databaseName = "meteoone-v1-v4-migration-test.db"

    @get:Rule
    val migrationHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        MeteoOneDatabase::class.java,
    )

    @Test
    fun v1FusedSnapshotSurvivesThroughV4WithEmptyNewEvidence() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.deleteDatabase(databaseName)

        migrationHelper.createDatabase(databaseName, 1).use { database ->
            database.execSQL(
                """
                INSERT INTO forecast_snapshots (
                    coordinate_key,
                    latitude_tenths,
                    longitude_tenths,
                    generated_at_epoch_second,
                    generated_at_nano,
                    elevation_meters,
                    time_zone_id
                ) VALUES ('599:303', 599, 303, 1000, 123456789, 12, 'UTC')
                """.trimIndent(),
            )
            database.execSQL(
                """
                INSERT INTO forecast_hourly (
                    coordinate_key,
                    position,
                    time_epoch_second,
                    time_nano,
                    temperature_c,
                    condition,
                    provider_count,
                    independent_evidence_count,
                    agreement
                ) VALUES ('599:303', 0, 4600, 987654321, 7.5, 'CLEAR', 1, 1, 'INSUFFICIENT')
                """.trimIndent(),
            )
        }

        val latest = Room.databaseBuilder(context, MeteoOneDatabase::class.java, databaseName)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)
            .allowMainThreadQueries()
            .build()
        try {
            val stored = assertNotNull(
                RoomForecastSnapshotStore(latest.forecastSnapshotDao()).read(
                    ForecastCoordinate(59.9, 30.3),
                ),
            )
            assertEquals(7.5, stored.forecast.hourly.single().weather.temperatureC)
            assertEquals(emptyList(), stored.sourceForecasts)
            assertEquals(emptyList(), stored.failedSources)

            val sqlite = latest.openHelper.readableDatabase
            assertEquals(1L, sqlite.count("forecast_snapshots"))
            assertEquals(1L, sqlite.count("forecast_hourly"))
            assertEquals(0L, sqlite.count("forecast_sources"))
            assertEquals(0L, sqlite.count("forecast_source_hourly"))
            assertEquals(0L, sqlite.count("forecast_failed_sources"))
            assertEquals(0L, sqlite.count("verification_forecast_runs"))
            assertEquals(0L, sqlite.count("verification_forecast_hourly"))
            assertEquals(0L, sqlite.count("verification_observation_stations"))
            assertEquals(0L, sqlite.count("verification_surface_observations"))
            assertEquals(0L, sqlite.count("verification_precipitation_observations"))
        } finally {
            latest.close()
            context.deleteDatabase(databaseName)
        }
    }


    @Test
    fun v3ForecastHistorySurvivesObservationMigrationToV4() = runBlocking {
        val migrationDatabaseName = "meteoone-v3-v4-migration-test.db"
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.deleteDatabase(migrationDatabaseName)

        migrationHelper.createDatabase(migrationDatabaseName, 3).use { database ->
            database.execSQL(
                """
                INSERT INTO verification_forecast_runs (
                    coordinate_key,
                    latitude_tenths,
                    longitude_tenths,
                    provider,
                    model_family,
                    model_run_epoch_second,
                    model_run_nano,
                    first_captured_at_epoch_second,
                    first_captured_at_nano,
                    elevation_meters,
                    time_zone_id
                ) VALUES (
                    '599:303', 599, 303, 'OPEN_METEO', 'ECMWF_IFS',
                    1000, 0, 1100, 0, 12, 'UTC'
                )
                """.trimIndent(),
            )
            database.execSQL(
                """
                INSERT INTO verification_forecast_hourly (
                    coordinate_key,
                    provider,
                    model_family,
                    model_run_epoch_second,
                    model_run_nano,
                    valid_time_epoch_second,
                    valid_time_nano,
                    lead_seconds,
                    lead_nano,
                    temperature_c
                ) VALUES (
                    '599:303', 'OPEN_METEO', 'ECMWF_IFS',
                    1000, 0, 4600, 0, 3600, 0, 7.5
                )
                """.trimIndent(),
            )
        }

        val latest = Room.databaseBuilder(
            context,
            MeteoOneDatabase::class.java,
            migrationDatabaseName,
        ).addMigrations(MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6)
            .allowMainThreadQueries()
            .build()
        try {
            val sqlite = latest.openHelper.readableDatabase
            assertEquals(1L, sqlite.count("verification_forecast_runs"))
            assertEquals(1L, sqlite.count("verification_forecast_hourly"))
            assertEquals(0L, sqlite.count("verification_observation_stations"))
            assertEquals(0L, sqlite.count("verification_surface_observations"))
            assertEquals(0L, sqlite.count("verification_precipitation_observations"))
        } finally {
            latest.close()
            context.deleteDatabase(migrationDatabaseName)
        }
    }

    @Test
    fun legacyReceiptRemainsUnknownEvenAfterDuplicateImport() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.deleteDatabase(databaseName)
        migrationHelper.createDatabase(databaseName, 5).use { db ->
            db.execSQL("INSERT INTO verification_observation_stations VALUES ('source', 'station', 0.0, 0.0, NULL)")
            db.execSQL("INSERT INTO verification_surface_observations VALUES ('source', 'station', 1000, 0, 2.0, NULL, NULL, NULL)")
        }
        val latest = Room.databaseBuilder(context, MeteoOneDatabase::class.java, databaseName)
            .addMigrations(MIGRATION_5_6)
            .allowMainThreadQueries()
            .build()
        try {
            val dao = latest.verificationObservationDao()
            val old = dao.readSurfaceSince("source", "station", 0, 0).single()
            assertEquals(2.0, old.temperatureC)
            assertEquals(null, old.temperatureAvailableAt)
            val station = assertNotNull(dao.readStationForSeries("source", "station"))
            val duplicate = old.copy(temperatureAvailableAt = "2026-01-01T00:00:00Z")
            dao.archive(station, listOf(duplicate), emptyList(), 0, 0)
            assertEquals(old, dao.readSurfaceSince("source", "station", 0, 0).single())
        } finally {
            latest.close()
            context.deleteDatabase(databaseName)
        }
    }

    private fun androidx.sqlite.db.SupportSQLiteDatabase.count(table: String): Long =
        query("SELECT COUNT(*) FROM `$table`").use { cursor ->
            check(cursor.moveToFirst())
            cursor.getLong(0)
        }
}
