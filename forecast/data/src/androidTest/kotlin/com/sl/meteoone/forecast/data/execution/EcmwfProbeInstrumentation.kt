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
import com.sl.meteoone.core.network.BoundedHttpsRequest
import com.sl.meteoone.core.network.BoundedHttpsResult
import com.sl.meteoone.core.network.DefaultBoundedHttpsTransport
import com.sl.meteoone.forecast.domain.ForecastDiagnosticFailure
import com.sl.meteoone.forecast.domain.ForecastDiagnosticProbe
import java.net.URI
import java.time.Instant

class EcmwfProbeInstrumentation : Instrumentation() {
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
                check(provider == ForecastProvider.ECMWF_OPEN_DATA)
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
            val modelRun = Instant.parse("2026-12-03T06:00:00Z")
            val generatedAt = Instant.parse("2026-12-03T17:30:00Z")
            val coordinate = ForecastCoordinate(0.0, 0.0)
            val location = ForecastLocation(
                latitude = coordinate.latitude,
                longitude = coordinate.longitude,
                elevationMeters = null,
                timeZoneId = "UTC",
            )
            val transport = DefaultBoundedHttpsTransport()
            val control = transport.newCall(
                BoundedHttpsRequest(URI("https://www.google.com/generate_204"), 1024L),
            ).execute()
            val controlStatus = when (control) {
                is BoundedHttpsResult.Success -> "status=${control.response.statusCode}"
                is BoundedHttpsResult.Failure -> "failure=${control.reason}"
            }
            System.err.println("ECMWF_PROBE_IO HTTPS control $controlStatus")
            val forecast = productionForecastSourceExecutor(
                targetContext,
                transport,
                probe,
            ).ecmwf(modelRun, 12, coordinate, location, generatedAt)
            check(forecast.origin.provider == ForecastProvider.ECMWF_OPEN_DATA)
            check(forecast.origin.modelFamily == ModelFamily.ECMWF_IFS)
            check(forecast.origin.modelRun == modelRun)
            val hour = forecast.hourly.single()
            check(hour.time == modelRun.plusSeconds(12 * 3600L))
            check(hour.temperatureC?.isFinite() == true)
            check(nativeDecodes == 1 && failures.isEmpty())
            evidence.putString("evidence", "ECMWF_ANDROID_JNI=PASS nativeDecodes=$nativeDecodes transport=live-https temperatureC=${hour.temperatureC} api=${Build.VERSION.SDK_INT} abis=${Build.SUPPORTED_ABIS.joinToString(",")}")
            finish(Activity.RESULT_OK, evidence)
        } catch (error: Throwable) {
            evidence.putString("evidence", "ECMWF_ANDROID_JNI=FAIL nativeDecodes=$nativeDecodes failures=$failures error=${error.javaClass.name} ${error.message?.take(500)}")
            finish(Activity.RESULT_CANCELED, evidence)
        }
    }
}
