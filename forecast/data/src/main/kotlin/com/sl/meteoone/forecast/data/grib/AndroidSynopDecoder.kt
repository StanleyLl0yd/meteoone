package com.sl.meteoone.forecast.data.grib

import android.content.Context
import java.time.DateTimeException
import java.time.Instant

/** Native surface report; independent of any observation transport or persistence. */
data class DecodedSynopSurface(
    val wmoId: String,
    val observedAt: Instant,
    val latitude: Double,
    val longitude: Double,
    val elevationMeters: Double?,
    val temperatureKelvin: Double?,
    val seaLevelPressurePa: Double?,
    val windSpeedMps: Double?,
    val windDirectionDegrees: Double?,
)

fun androidSynopDecoder(context: Context): (ByteArray) -> DecodedSynopSurface? {
    val session = AndroidEcCodesNativeSession(context.applicationContext)
    return { payload ->
        try {
            val decoded = session.decodeSynop(payload)
            DecodedSynopSurface(
                wmoId = decoded.wmoId,
                observedAt = decoded.observedAt,
                latitude = decoded.latitude,
                longitude = decoded.longitude,
                elevationMeters = decoded.elevationMeters,
                temperatureKelvin = decoded.temperatureKelvin,
                seaLevelPressurePa = decoded.seaLevelPressurePa,
                windSpeedMps = decoded.windSpeedMps,
                windDirectionDegrees = decoded.windDirectionDegrees,
            )
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: DateTimeException) {
            null
        }
    }
}
