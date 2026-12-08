package com.sl.meteoone.core.network

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ProtocolException
import java.net.SocketException
import java.net.UnknownHostException
import javax.net.ssl.SSLException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.CookieJar
import okhttp3.OkHttpClient
import okhttp3.Request

class DefaultBoundedHttpsTransport : BoundedHttpsTransport {
    private val callFactory: Call.Factory

    constructor() : this(createClient())

    internal constructor(callFactory: Call.Factory) {
        this.callFactory = callFactory
    }

    override fun newCall(request: BoundedHttpsRequest): BoundedHttpsCall {
        val builder = Request.Builder()
            .url(request.uri.toASCIIString())
            .get()
            .header("Accept-Encoding", "identity")

        request.headers.forEach { (name, value) ->
            builder.header(name, value)
        }

        return OkHttpBoundedCall(
            delegate = callFactory.newCall(builder.build()),
            maxResponseBytes = request.maxResponseBytes,
        )
    }

    internal companion object {
        fun createClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .cookieJar(CookieJar.NO_COOKIES)
            .build()
    }
}

private class OkHttpBoundedCall(
    private val delegate: Call,
    private val maxResponseBytes: Long,
) : BoundedHttpsCall {
    private val explicitlyCancelled = AtomicBoolean(false)

    override fun execute(): BoundedHttpsResult {
        if (explicitlyCancelled.get()) {
            return BoundedHttpsResult.Failure(BoundedHttpsFailureReason.CANCELLED)
        }

        return try {
            delegate.execute().use { response ->
                val contentEncodings = response.headers.values("Content-Encoding")
                if (
                    contentEncodings.size > 1 ||
                    contentEncodings.any { !it.equals("identity", ignoreCase = true) }
                ) {
                    return BoundedHttpsResult.Failure(BoundedHttpsFailureReason.INVALID_RESPONSE)
                }

                val contentLengths = response.headers.values("Content-Length")
                if (contentLengths.size > 1) {
                    return BoundedHttpsResult.Failure(BoundedHttpsFailureReason.INVALID_RESPONSE)
                }
                val declaredLength = contentLengths.singleOrNull()?.let { raw ->
                    raw.toLongOrNull()?.takeIf { it >= 0 }
                        ?: return BoundedHttpsResult.Failure(BoundedHttpsFailureReason.INVALID_RESPONSE)
                }
                if (declaredLength != null && declaredLength > maxResponseBytes) {
                    return BoundedHttpsResult.Failure(BoundedHttpsFailureReason.RESPONSE_TOO_LARGE)
                }

                val body = response.body.byteStream().use { input ->
                    val output = ByteArrayOutputStream(minOf(maxResponseBytes, 8192L).toInt())
                    val buffer = ByteArray(8192)
                    var total = 0L
                    val probeLimit = maxResponseBytes + 1
                    while (total < probeLimit) {
                        val remaining = probeLimit - total
                        val count = input.read(
                            buffer,
                            0,
                            minOf(buffer.size.toLong(), remaining).toInt(),
                        )
                        if (count < 0) break
                        if (count == 0) continue
                        total += count
                        if (total > maxResponseBytes) {
                            return BoundedHttpsResult.Failure(
                                BoundedHttpsFailureReason.RESPONSE_TOO_LARGE,
                            )
                        }
                        output.write(buffer, 0, count)
                    }
                    output.toByteArray()
                }

                if (declaredLength != null && declaredLength != body.size.toLong()) {
                    return BoundedHttpsResult.Failure(BoundedHttpsFailureReason.INVALID_RESPONSE)
                }

                val headers = response.headers.names().associateWith { name ->
                    response.headers.values(name).toList()
                }
                BoundedHttpsResult.Success(
                    BoundedHttpsResponse(
                        statusCode = response.code,
                        headers = headers,
                        body = body,
                    ),
                )
            }
        } catch (error: IOException) {
            if (explicitlyCancelled.get()) {
                BoundedHttpsResult.Failure(BoundedHttpsFailureReason.CANCELLED)
            } else {
                BoundedHttpsResult.Failure(BoundedHttpsFailureReason.IO, ioKind = classifyIo(error))
            }
        }
    }

    override fun cancel() {
        explicitlyCancelled.set(true)
        delegate.cancel()
    }
}

private fun classifyIo(error: IOException): BoundedHttpsIoKind? =
    generateSequence<Throwable>(error) { it.cause }.take(8).firstNotNullOfOrNull { cause ->
        when (cause) {
            is UnknownHostException -> BoundedHttpsIoKind.DNS
            is SSLException -> BoundedHttpsIoKind.TLS
            is InterruptedIOException -> BoundedHttpsIoKind.TIMEOUT_OR_INTERRUPTED
            is ProtocolException -> BoundedHttpsIoKind.PROTOCOL
            is SocketException -> BoundedHttpsIoKind.CONNECTION
            else -> null
        }
    }
