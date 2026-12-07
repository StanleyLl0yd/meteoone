package com.sl.meteoone.forecast.data.execution

import android.app.Activity
import android.app.Instrumentation
import android.os.Build
import android.os.Bundle
import android.os.Process
import com.sl.meteoone.core.model.ForecastCoordinate
import com.sl.meteoone.core.model.ForecastLocation
import com.sl.meteoone.core.model.ForecastProvider
import com.sl.meteoone.core.model.ModelFamily
import com.sl.meteoone.core.network.DefaultBoundedHttpsTransport
import com.sl.meteoone.forecast.domain.ForecastDiagnosticFailure
import com.sl.meteoone.forecast.domain.ForecastDiagnosticProbe
import java.time.Instant
import com.sl.meteoone.forecast.domain.ForecastOfficialRunPolicy

class DwdProbeInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val evidence = Bundle()
        val failures = mutableListOf<ForecastDiagnosticFailure>()
        var nativeDecodes = 0
        val probe = object : ForecastDiagnosticProbe {
            override val collecting = true
            override fun nativeDecodeSucceeded(provider: ForecastProvider) {
                check(provider == ForecastProvider.DWD_OPEN_DATA)
                nativeDecodes++
            }
            override fun sourceFailure(
                provider: ForecastProvider,
                family: ModelFamily,
                failure: ForecastDiagnosticFailure,
            ) {
                failures += failure
            }
        }
        try {
            check(Build.VERSION.SDK_INT == 33)
            check(Process.is64Bit())
            check(Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a")
            val generatedAt = Instant.now()
            val modelRun = ForecastOfficialRunPolicy.selectModelRun(generatedAt)
            val lead = ForecastOfficialRunPolicy.hourlyForecastHour(modelRun, generatedAt)
            val coordinate = ForecastCoordinate(0.0, 0.0)
            val location = ForecastLocation(
                latitude = coordinate.latitude,
                longitude = coordinate.longitude,
                elevationMeters = null,
                timeZoneId = "UTC",
            )
            val forecast = productionForecastSourceExecutor(
                targetContext,
                DefaultBoundedHttpsTransport(),
                probe,
            ).dwd(modelRun, lead, coordinate, location, generatedAt)
            check(forecast.origin.provider == ForecastProvider.DWD_OPEN_DATA)
            check(forecast.origin.modelFamily == ModelFamily.DWD_ICON)
            check(forecast.origin.modelRun == modelRun)
            val hour = forecast.hourly.single()
            check(hour.time == modelRun.plusSeconds(lead * 3600L))
            val temperature = checkNotNull(hour.temperatureC)
            check(temperature.isFinite() && temperature in -90.0..65.0)
            check(nativeDecodes == 1 && failures.isEmpty())
            evidence.putString("evidence", "DWD_ANDROID_JNI=PASS nativeDecodes=$nativeDecodes transport=live-https run=$modelRun lead=$lead temperatureC=${hour.temperatureC} api=${Build.VERSION.SDK_INT} abis=${Build.SUPPORTED_ABIS.joinToString(",")}")
            finish(Activity.RESULT_OK, evidence)
        } catch (error: Throwable) {
            evidence.putString("evidence", "DWD_ANDROID_JNI=FAIL nativeDecodes=$nativeDecodes failures=$failures error=${error.javaClass.name}")
            finish(Activity.RESULT_CANCELED, evidence)
        }
    }
}
