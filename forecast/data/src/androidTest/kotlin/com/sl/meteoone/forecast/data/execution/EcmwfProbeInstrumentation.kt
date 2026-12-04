package com.sl.meteoone.forecast.data.execution

import android.app.Activity
import android.app.Instrumentation
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.util.Log
import com.sl.meteoone.core.model.ForecastCoordinate
import com.sl.meteoone.core.model.ForecastLocation
import com.sl.meteoone.core.model.ForecastProvider
import com.sl.meteoone.core.model.ModelFamily
import com.sl.meteoone.core.network.BoundedHttpsCall
import com.sl.meteoone.core.network.BoundedHttpsResponse
import com.sl.meteoone.core.network.BoundedHttpsResult
import com.sl.meteoone.core.network.BoundedHttpsTransport
import com.sl.meteoone.forecast.domain.ForecastDiagnosticFailure
import com.sl.meteoone.forecast.domain.ForecastDiagnosticProbe
import java.time.Instant

private const val PROBE_TAG = "MeteoOneEcmwfProbe"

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
                Log.i(PROBE_TAG, "native decode returned")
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
            Log.i(PROBE_TAG, "instrumentation started")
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
            val prefix = "https://data.ecmwf.int/forecasts/20261203/06z/ifs/0p25/oper/20261203060000-12h-oper-fc"
            val assets = context.assets
            val index = assets.open("ecmwf_probe/index").use { it.readBytes() }
            val field = assets.open("ecmwf_probe/field").use { it.readBytes() }
            val contentRange = assets.open("ecmwf_probe/content-range").bufferedReader().use { it.readText().trim() }
            val range = assets.open("ecmwf_probe/range").bufferedReader().use { it.readText().trim() }
            Log.i(PROBE_TAG, "replay fixtures read")
            var calls = 0
            val replay = BoundedHttpsTransport { request ->
                object : BoundedHttpsCall {
                    override fun execute(): BoundedHttpsResult {
                        calls++
                        val response = when (calls) {
                            1 -> {
                                check(request.uri.toString() == "$prefix.index" && request.headers.isEmpty())
                                BoundedHttpsResponse(200, emptyMap(), index)
                            }
                            2 -> {
                                check(request.uri.toString() == "$prefix.grib2")
                                check(request.headers == mapOf("Range" to range, "Accept-Encoding" to "identity"))
                                check(request.maxResponseBytes == field.size.toLong())
                                BoundedHttpsResponse(206, mapOf("Content-Range" to listOf(contentRange)), field)
                            }
                            else -> error("Unexpected extra request")
                        }
                        check(response.body.size.toLong() <= request.maxResponseBytes)
                        Log.i(PROBE_TAG, "serving validated replay response $calls")
                        return BoundedHttpsResult.Success(response)
                    }
                    override fun cancel() = Unit
                }
            }
            Log.i(PROBE_TAG, "entering production executor")
            val forecast = productionForecastSourceExecutor(
                targetContext,
                replay,
                probe,
            ).ecmwf(modelRun, 12, coordinate, location, generatedAt)
            Log.i(PROBE_TAG, "production executor returned")
            check(forecast.origin.provider == ForecastProvider.ECMWF_OPEN_DATA)
            check(forecast.origin.modelFamily == ModelFamily.ECMWF_IFS)
            check(forecast.origin.modelRun == modelRun)
            val hour = forecast.hourly.single()
            check(hour.time == modelRun.plusSeconds(12 * 3600L))
            check(hour.temperatureC?.isFinite() == true)
            check(nativeDecodes == 1 && failures.isEmpty() && calls == 2)
            evidence.putString("evidence", "ECMWF_ANDROID_JNI=PASS nativeDecodes=$nativeDecodes transport=recorded-live-http temperatureC=${hour.temperatureC} api=${Build.VERSION.SDK_INT} abis=${Build.SUPPORTED_ABIS.joinToString(",")}")
            finish(Activity.RESULT_OK, evidence)
        } catch (error: Throwable) {
            evidence.putString("evidence", "ECMWF_ANDROID_JNI=FAIL nativeDecodes=$nativeDecodes failures=$failures error=${error.javaClass.name} ${error.message?.take(500)}")
            finish(Activity.RESULT_CANCELED, evidence)
        }
    }
}
