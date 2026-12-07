package com.sl.meteoone.forecast.data.execution

import android.app.Activity
import android.app.Instrumentation
import android.os.Build
import android.os.Bundle
import android.os.Process
import com.sl.meteoone.core.network.BoundedHttpsRequest
import com.sl.meteoone.core.network.BoundedHttpsResult
import com.sl.meteoone.core.network.DefaultBoundedHttpsTransport
import java.net.URI
import javax.net.ssl.HttpsURLConnection

class GhcnhProbeInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val evidence = Bundle()
        val limit = 8L * 1024 * 1024
        val uri = URI.create("https://www.ncei.noaa.gov/oa/global-historical-climatology-network/hourly/doc/ghcnh-station-list.txt")
        try {
            check(Build.VERSION.SDK_INT == 33)
            check(Process.is64Bit())
            check(Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a")
            val start = System.nanoTime()
            val result = DefaultBoundedHttpsTransport().newCall(BoundedHttpsRequest(uri, limit)).execute()
            val elapsed = (System.nanoTime() - start) / 1_000_000L
            val production = when (result) {
                is BoundedHttpsResult.Success -> "status=${result.response.statusCode} bytes=${result.response.body.size}"
                is BoundedHttpsResult.Failure -> "reason=${result.reason} status=${result.httpStatus}"
            }
            val control = if (result is BoundedHttpsResult.Success && result.response.statusCode == 200) {
                "not_needed"
            } else {
                val connection = uri.toURL().openConnection() as HttpsURLConnection
                try {
                    connection.connectTimeout = 10000
                    connection.readTimeout = 30000
                    connection.instanceFollowRedirects = false
                    connection.setRequestProperty("Accept-Encoding", "identity")
                    "status=${connection.responseCode}"
                } catch (error: Exception) {
                    generateSequence<Throwable>(error) { it.cause }.take(6).joinToString(",") { it.javaClass.simpleName }
                } finally {
                    connection.disconnect()
                }
            }
            evidence.putString("evidence", "GHCNH_ANDROID_PROBE production=$production ms=$elapsed control=$control")
            finish(Activity.RESULT_OK, evidence)
        } catch (error: Throwable) {
            evidence.putString("evidence", "GHCNH_ANDROID_PROBE_ERROR ${error.javaClass.simpleName}")
            finish(Activity.RESULT_CANCELED, evidence)
        }
    }
}
