package com.sl.meteoone.forecast.data.grib

import android.content.Context
import com.sl.meteoone.verification.data.wis2.Wis2DecodedSurface
import com.sl.meteoone.verification.data.wis2.Wis2SurfaceDecoder
import java.time.DateTimeException

fun androidWis2SurfaceDecoder(context: Context): Wis2SurfaceDecoder {
    val session = AndroidEcCodesNativeSession(context.applicationContext)
    return Wis2SurfaceDecoder { payload ->
        try {
            val decoded = session.decodeSynop(payload)
            Wis2DecodedSurface(
                wmoId = decoded.wmoId,
                observedAt = decoded.observedAt,
                latitude = decoded.latitude,
                longitude = decoded.longitude,
                elevationMeters = decoded.elevationMeters,
                temperatureKelvin = decoded.temperatureKelvin,
                pressureSeaLevelPa = decoded.seaLevelPressurePa,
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
