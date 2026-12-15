package com.sl.meteoone.forecast.data.grib

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith
import java.time.Instant

class SerializedEcCodesNativeApiTest {
    @Test
    fun serializesConcurrentDecodeCalls() {
        val firstEntered = CountDownLatch(1)
        val releaseFirst = CountDownLatch(1)
        val secondStarted = CountDownLatch(1)
        val secondEntered = CountDownLatch(1)
        val callCount = AtomicInteger()
        val delegate = object : EcCodesNativeApi {
            override fun configureDefinitions(definitionsPath: String) = Unit

            override fun decode(
                payload: ByteArray,
                maxMessages: Int,
                maxTotalValues: Int,
            ): Array<NativeGribMessage> {
                when (callCount.incrementAndGet()) {
                    1 -> {
                        firstEntered.countDown()
                        check(releaseFirst.await(WAIT_SECONDS, TimeUnit.SECONDS))
                    }
                    2 -> secondEntered.countDown()
                    else -> error("unexpected decode call")
                }
                return emptyArray()
            }
        }
        val api = SerializedEcCodesNativeApi(delegate)
        val executor = Executors.newFixedThreadPool(2)

        try {
            val first = executor.submit {
                api.decode(byteArrayOf(1), maxMessages = 1, maxTotalValues = 1)
            }
            assertTrue(firstEntered.await(WAIT_SECONDS, TimeUnit.SECONDS))

            val second = executor.submit {
                secondStarted.countDown()
                api.decode(byteArrayOf(2), maxMessages = 1, maxTotalValues = 1)
            }
            assertTrue(secondStarted.await(WAIT_SECONDS, TimeUnit.SECONDS))
            assertFalse(secondEntered.await(BLOCKED_PROBE_MILLIS, TimeUnit.MILLISECONDS))

            releaseFirst.countDown()
            first.get(WAIT_SECONDS, TimeUnit.SECONDS)
            second.get(WAIT_SECONDS, TimeUnit.SECONDS)

            assertTrue(secondEntered.await(WAIT_SECONDS, TimeUnit.SECONDS))
            assertEquals(2, callCount.get())
        } finally {
            releaseFirst.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun serializesConfigurationAgainstDecode() {
        val configureEntered = CountDownLatch(1)
        val releaseConfigure = CountDownLatch(1)
        val decodeStarted = CountDownLatch(1)
        val decodeEntered = CountDownLatch(1)
        val delegate = object : EcCodesNativeApi {
            override fun configureDefinitions(definitionsPath: String) {
                configureEntered.countDown()
                check(releaseConfigure.await(WAIT_SECONDS, TimeUnit.SECONDS))
            }

            override fun decode(
                payload: ByteArray,
                maxMessages: Int,
                maxTotalValues: Int,
            ): Array<NativeGribMessage> {
                decodeEntered.countDown()
                return emptyArray()
            }
        }
        val api = SerializedEcCodesNativeApi(delegate)
        val executor = Executors.newFixedThreadPool(2)

        try {
            val configure = executor.submit {
                api.configureDefinitions("/definitions")
            }
            assertTrue(configureEntered.await(WAIT_SECONDS, TimeUnit.SECONDS))

            val decode = executor.submit {
                decodeStarted.countDown()
                api.decode(byteArrayOf(1), maxMessages = 1, maxTotalValues = 1)
            }
            assertTrue(decodeStarted.await(WAIT_SECONDS, TimeUnit.SECONDS))
            assertFalse(decodeEntered.await(BLOCKED_PROBE_MILLIS, TimeUnit.MILLISECONDS))

            releaseConfigure.countDown()
            configure.get(WAIT_SECONDS, TimeUnit.SECONDS)
            decode.get(WAIT_SECONDS, TimeUnit.SECONDS)

            assertTrue(decodeEntered.await(WAIT_SECONDS, TimeUnit.SECONDS))
        } finally {
            releaseConfigure.countDown()
            executor.shutdownNow()
        }
    }


    @Test
    fun serializesSynopAgainstGrib() {
        val gribEntered = CountDownLatch(1)
        val releaseGrib = CountDownLatch(1)
        val synopStarted = CountDownLatch(1)
        val synopEntered = CountDownLatch(1)
        val decoded = NativeSynopMessage.fromNative(doubleArrayOf(
            26063.0, 2026.0, 12.0, 15.0, 15.0, 0.0, 59.9667, 30.3,
            6.0, 268.05, 101380.0, 1.0, 50.0,
        ))
        val delegate = object : EcCodesNativeApi {
            override fun configureDefinitions(definitionsPath: String) = Unit
            override fun decode(payload: ByteArray, maxMessages: Int, maxTotalValues: Int): Array<NativeGribMessage> {
                gribEntered.countDown()
                check(releaseGrib.await(WAIT_SECONDS, TimeUnit.SECONDS))
                return emptyArray()
            }
            override fun decodeSynop(payload: ByteArray): NativeSynopMessage {
                synopEntered.countDown()
                return decoded
            }
        }
        val api = SerializedEcCodesNativeApi(delegate)
        val executor = Executors.newFixedThreadPool(2)
        try {
            val grib = executor.submit { api.decode(byteArrayOf(1), 1, 1) }
            assertTrue(gribEntered.await(WAIT_SECONDS, TimeUnit.SECONDS))
            val synop = executor.submit<NativeSynopMessage> {
                synopStarted.countDown()
                api.decodeSynop(byteArrayOf(2))
            }
            assertTrue(synopStarted.await(WAIT_SECONDS, TimeUnit.SECONDS))
            assertFalse(synopEntered.await(BLOCKED_PROBE_MILLIS, TimeUnit.MILLISECONDS))
            releaseGrib.countDown()
            grib.get(WAIT_SECONDS, TimeUnit.SECONDS)
            assertEquals(decoded, synop.get(WAIT_SECONDS, TimeUnit.SECONDS))
        } finally {
            releaseGrib.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun validatesNativeSynopResultShapeAndIdentity() {
        val raw = doubleArrayOf(1234.0, 2026.0, 12.0, 15.0, 15.0, 0.0,
            59.0, 30.0, Double.NaN, 268.05, 101380.0, 0.0, Double.NaN)
        val decoded = NativeSynopMessage.fromNative(raw)
        assertEquals("01234", decoded.wmoId)
        assertEquals(Instant.parse("2026-12-15T15:00:00Z"), decoded.observedAt)
        assertEquals(null, decoded.elevationMeters)
        assertEquals(null, decoded.windDirectionDegrees)
        assertFailsWith<IllegalArgumentException> { NativeSynopMessage.fromNative(raw.copyOf(12)) }
        assertFailsWith<IllegalArgumentException> { NativeSynopMessage.fromNative(raw.copyOf().apply { this[0] = 1234.5 }) }
        assertFailsWith<IllegalArgumentException> { NativeSynopMessage.fromNative(raw.copyOf().apply { this[6] = 91.0 }) }
        assertFailsWith<IllegalArgumentException> { NativeSynopMessage.fromNative(raw.copyOf().apply { this[9] = Double.POSITIVE_INFINITY }) }
    }

    private companion object {
        const val WAIT_SECONDS = 5L
        const val BLOCKED_PROBE_MILLIS = 200L
    }
}
