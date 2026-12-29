package com.sl.meteoone.core.database

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        ForecastSnapshotEntity::class,
        ForecastPublicationEntity::class,
        ForecastHourlyEntity::class,
        ForecastSourceEntity::class,
        ForecastSourceHourlyEntity::class,
        ForecastFailedSourceEntity::class,
        VerificationForecastRunEntity::class,
        VerificationForecastHourlyEntity::class,
        VerificationObservationStationEntity::class,
        VerificationSurfaceObservationEntity::class,
        VerificationPrecipitationObservationEntity::class,
    ],
    version = 6,
    exportSchema = true,
)
internal abstract class MeteoOneDatabase : RoomDatabase() {
    abstract fun forecastSnapshotDao(): ForecastSnapshotDao
    abstract fun forecastVerificationHistoryDao(): ForecastVerificationHistoryDao
    abstract fun verificationObservationDao(): VerificationObservationDao
}

internal val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `forecast_sources` (
                `coordinate_key` TEXT NOT NULL,
                `provider` TEXT NOT NULL,
                `model_family` TEXT NOT NULL,
                `model_run_epoch_second` INTEGER,
                `model_run_nano` INTEGER,
                `generated_at_epoch_second` INTEGER NOT NULL,
                `generated_at_nano` INTEGER NOT NULL,
                PRIMARY KEY(`coordinate_key`, `provider`, `model_family`),
                FOREIGN KEY(`coordinate_key`) REFERENCES `forecast_snapshots`(`coordinate_key`)
                    ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_forecast_sources_coordinate_key` " +
                "ON `forecast_sources` (`coordinate_key`)",
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `forecast_source_hourly` (
                `coordinate_key` TEXT NOT NULL,
                `provider` TEXT NOT NULL,
                `model_family` TEXT NOT NULL,
                `position` INTEGER NOT NULL,
                `time_epoch_second` INTEGER NOT NULL,
                `time_nano` INTEGER NOT NULL,
                `temperature_c` REAL,
                `feels_like_c` REAL,
                `dew_point_c` REAL,
                `humidity_percent` REAL,
                `pressure_sea_level_hpa` REAL,
                `wind_speed_mps` REAL,
                `wind_gust_mps` REAL,
                `wind_direction_degrees` REAL,
                `precipitation_mm` REAL,
                `precipitation_probability_percent` REAL,
                `cloud_cover_percent` REAL,
                `visibility_meters` REAL,
                `condition` TEXT NOT NULL,
                `wind_gust_interval_start_epoch_second` INTEGER,
                `wind_gust_interval_start_nano` INTEGER,
                `precipitation_interval_start_epoch_second` INTEGER,
                `precipitation_interval_start_nano` INTEGER,
                PRIMARY KEY(`coordinate_key`, `provider`, `model_family`, `position`),
                FOREIGN KEY(`coordinate_key`, `provider`, `model_family`)
                    REFERENCES `forecast_sources`(`coordinate_key`, `provider`, `model_family`)
                    ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_forecast_source_hourly_coordinate_key_provider_model_family` " +
                "ON `forecast_source_hourly` (`coordinate_key`, `provider`, `model_family`)",
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `forecast_failed_sources` (
                `coordinate_key` TEXT NOT NULL,
                `provider` TEXT NOT NULL,
                `model_family` TEXT NOT NULL,
                PRIMARY KEY(`coordinate_key`, `provider`, `model_family`),
                FOREIGN KEY(`coordinate_key`) REFERENCES `forecast_snapshots`(`coordinate_key`)
                    ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_forecast_failed_sources_coordinate_key` " +
                "ON `forecast_failed_sources` (`coordinate_key`)",
        )
    }
}


internal val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `verification_forecast_runs` (
                `coordinate_key` TEXT NOT NULL,
                `latitude_tenths` INTEGER NOT NULL,
                `longitude_tenths` INTEGER NOT NULL,
                `provider` TEXT NOT NULL,
                `model_family` TEXT NOT NULL,
                `model_run_epoch_second` INTEGER NOT NULL,
                `model_run_nano` INTEGER NOT NULL,
                `first_captured_at_epoch_second` INTEGER NOT NULL,
                `first_captured_at_nano` INTEGER NOT NULL,
                `elevation_meters` INTEGER,
                `time_zone_id` TEXT NOT NULL,
                PRIMARY KEY(
                    `coordinate_key`,
                    `provider`,
                    `model_family`,
                    `model_run_epoch_second`,
                    `model_run_nano`
                )
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_verification_forecast_runs_coordinate_key` " +
                "ON `verification_forecast_runs` (`coordinate_key`)",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS " +
                "`index_verification_forecast_runs_model_run_epoch_second_model_run_nano` " +
                "ON `verification_forecast_runs` " +
                "(`model_run_epoch_second`, `model_run_nano`)",
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `verification_forecast_hourly` (
                `coordinate_key` TEXT NOT NULL,
                `provider` TEXT NOT NULL,
                `model_family` TEXT NOT NULL,
                `model_run_epoch_second` INTEGER NOT NULL,
                `model_run_nano` INTEGER NOT NULL,
                `valid_time_epoch_second` INTEGER NOT NULL,
                `valid_time_nano` INTEGER NOT NULL,
                `lead_seconds` INTEGER NOT NULL,
                `lead_nano` INTEGER NOT NULL,
                `temperature_c` REAL,
                `pressure_sea_level_hpa` REAL,
                `wind_speed_mps` REAL,
                `wind_direction_degrees` REAL,
                `precipitation_mm` REAL,
                `precipitation_interval_start_epoch_second` INTEGER,
                `precipitation_interval_start_nano` INTEGER,
                PRIMARY KEY(
                    `coordinate_key`,
                    `provider`,
                    `model_family`,
                    `model_run_epoch_second`,
                    `model_run_nano`,
                    `valid_time_epoch_second`,
                    `valid_time_nano`
                ),
                FOREIGN KEY(
                    `coordinate_key`,
                    `provider`,
                    `model_family`,
                    `model_run_epoch_second`,
                    `model_run_nano`
                ) REFERENCES `verification_forecast_runs`(
                    `coordinate_key`,
                    `provider`,
                    `model_family`,
                    `model_run_epoch_second`,
                    `model_run_nano`
                ) ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS " +
                "`index_verification_forecast_hourly_coordinate_key_provider_model_family_" +
                "model_run_epoch_second_model_run_nano` " +
                "ON `verification_forecast_hourly` " +
                "(`coordinate_key`, `provider`, `model_family`, " +
                "`model_run_epoch_second`, `model_run_nano`)",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS " +
                "`index_verification_forecast_hourly_valid_time_epoch_second_valid_time_nano` " +
                "ON `verification_forecast_hourly` " +
                "(`valid_time_epoch_second`, `valid_time_nano`)",
        )
    }
}


internal val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `verification_observation_stations` (
                `source_id` TEXT NOT NULL,
                `station_id` TEXT NOT NULL,
                `latitude` REAL NOT NULL,
                `longitude` REAL NOT NULL,
                `elevation_meters` REAL,
                PRIMARY KEY(`source_id`, `station_id`)
            )
            """.trimIndent(),
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `verification_surface_observations` (
                `source_id` TEXT NOT NULL,
                `station_id` TEXT NOT NULL,
                `observed_at_epoch_second` INTEGER NOT NULL,
                `observed_at_nano` INTEGER NOT NULL,
                `temperature_c` REAL,
                `pressure_sea_level_hpa` REAL,
                `wind_speed_mps` REAL,
                `wind_direction_degrees` REAL,
                PRIMARY KEY(
                    `source_id`,
                    `station_id`,
                    `observed_at_epoch_second`,
                    `observed_at_nano`
                ),
                FOREIGN KEY(`source_id`, `station_id`)
                    REFERENCES `verification_observation_stations`(`source_id`, `station_id`)
                    ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS " +
                "`index_verification_surface_observations_source_id_station_id` " +
                "ON `verification_surface_observations` (`source_id`, `station_id`)",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS " +
                "`index_verification_surface_observations_observed_at_epoch_second_observed_at_nano` " +
                "ON `verification_surface_observations` " +
                "(`observed_at_epoch_second`, `observed_at_nano`)",
        )
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `verification_precipitation_observations` (
                `source_id` TEXT NOT NULL,
                `station_id` TEXT NOT NULL,
                `interval_start_epoch_second` INTEGER NOT NULL,
                `interval_start_nano` INTEGER NOT NULL,
                `interval_end_epoch_second` INTEGER NOT NULL,
                `interval_end_nano` INTEGER NOT NULL,
                `amount_mm` REAL NOT NULL,
                PRIMARY KEY(
                    `source_id`,
                    `station_id`,
                    `interval_start_epoch_second`,
                    `interval_start_nano`,
                    `interval_end_epoch_second`,
                    `interval_end_nano`
                ),
                FOREIGN KEY(`source_id`, `station_id`)
                    REFERENCES `verification_observation_stations`(`source_id`, `station_id`)
                    ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS " +
                "`index_verification_precipitation_observations_source_id_station_id` " +
                "ON `verification_precipitation_observations` (`source_id`, `station_id`)",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS " +
                "`index_verification_precipitation_observations_interval_end_epoch_second_interval_end_nano` " +
                "ON `verification_precipitation_observations` " +
                "(`interval_end_epoch_second`, `interval_end_nano`)",
        )
    }
}

internal val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE IF NOT EXISTS `forecast_publications` (
                `sequence` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                `snapshot_key` TEXT NOT NULL,
                `target_key` TEXT NOT NULL,
                `published_at_epoch_second` INTEGER NOT NULL,
                `published_at_nano` INTEGER NOT NULL,
                `preliminary` INTEGER NOT NULL,
                FOREIGN KEY(`snapshot_key`) REFERENCES `forecast_snapshots`(`coordinate_key`)
                    ON UPDATE NO ACTION ON DELETE CASCADE
            )
            """.trimIndent(),
        )
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_forecast_publications_snapshot_key` ON `forecast_publications` (`snapshot_key`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_forecast_publications_target_key_sequence` ON `forecast_publications` (`target_key`, `sequence`)")
    }
}

internal val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        // Existing measurements have no trustworthy receipt time.
        for (field in listOf("temperature", "pressure", "wind_speed", "wind_direction")) {
            db.execSQL("ALTER TABLE verification_surface_observations ADD COLUMN ${field}_available_at TEXT")
        }
        db.execSQL("ALTER TABLE verification_precipitation_observations ADD COLUMN amount_available_at TEXT")
    }
}
