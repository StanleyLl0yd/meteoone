package com.sl.meteoone.forecast.data.grib

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Locale


class NativeGribMessage(
    val metadata: LongArray,
    val geometry: DoubleArray,
    val values: DoubleArray,
)


/** Decoded transport evidence, not yet admitted verification observations. */
data class NativeSynopMessage(
    val wmoId: String,
    val observedAt: Instant,
    val latitude: Double,
    val longitude: Double,
    val elevationMeters: Double?,
    val temperatureKelvin: Double?,
    val seaLevelPressurePa: Double?,
    val windSpeedMps: Double?,
    val windDirectionDegrees: Double?,
) {
    companion object {
        internal fun fromNative(values: DoubleArray): NativeSynopMessage {
            require(values.size == 13)
            fun integer(index: Int, range: IntRange): Int {
                val value = values[index]
                require(value.isFinite() && value >= range.first && value <= range.last)
                val integer = value.toInt()
                require(integer.toDouble() == value)
                return integer
            }
            fun optional(index: Int): Double? = values[index].let {
                require(it.isFinite() || it.isNaN())
                it.takeIf(Double::isFinite)
            }
            val wmoId = String.format(Locale.ROOT, "%05d", integer(0, 0..99999))
            val observedAt = LocalDateTime.of(
                integer(1, 1900..9999), integer(2, 1..12), integer(3, 1..31),
                integer(4, 0..23), integer(5, 0..59),
            ).toInstant(ZoneOffset.UTC)
            require(values[6].isFinite() && values[6] in -90.0..90.0)
            require(values[7].isFinite() && values[7] in -180.0..180.0)
            return NativeSynopMessage(
                wmoId, observedAt, values[6], values[7], optional(8), optional(9),
                optional(10), optional(11), optional(12),
            )
        }
    }
}

interface EcCodesNativeApi {
    fun decodeSynop(payload: ByteArray): NativeSynopMessage =
        throw UnsupportedOperationException("SYNOP decoding is unavailable")

    fun configureDefinitions(definitionsPath: String)

    fun decode(
        payload: ByteArray,
        maxMessages: Int,
        maxTotalValues: Int,
    ): Array<NativeGribMessage>
}

object EcCodesNativeLibrary {
    private const val DEFAULT_LIBRARY_NAME = "meteoone_grib_jni"
    private const val DEFAULT_IDENTITY = "<java.library.path>"
    private val loadLock = Any()

    @Volatile
    private var loadedIdentity: String? = null

    internal fun ensureDefaultLoaded() {
        if (loadedIdentity != null) return
        synchronized(loadLock) {
            if (loadedIdentity != null) return
            System.loadLibrary(DEFAULT_LIBRARY_NAME)
            loadedIdentity = DEFAULT_IDENTITY
        }
    }
}

object EcCodesNativeBridge {
    external fun nativeDecodeSynop(payload: ByteArray): DoubleArray

    external fun nativeConfigureDefinitions(definitionsPath: String)

    external fun nativeDecode(
        payload: ByteArray,
        maxMessages: Int,
        maxTotalValues: Int,
    ): Array<NativeGribMessage>
}

private object BridgeEcCodesNativeApi : EcCodesNativeApi {
    override fun decodeSynop(payload: ByteArray): NativeSynopMessage {
        EcCodesNativeLibrary.ensureDefaultLoaded()
        return NativeSynopMessage.fromNative(EcCodesNativeBridge.nativeDecodeSynop(payload))
    }

    override fun configureDefinitions(definitionsPath: String) {
        EcCodesNativeLibrary.ensureDefaultLoaded()
        EcCodesNativeBridge.nativeConfigureDefinitions(definitionsPath)
    }

    override fun decode(
        payload: ByteArray,
        maxMessages: Int,
        maxTotalValues: Int,
    ): Array<NativeGribMessage> {
        EcCodesNativeLibrary.ensureDefaultLoaded()
        return EcCodesNativeBridge.nativeDecode(
            payload = payload,
            maxMessages = maxMessages,
            maxTotalValues = maxTotalValues,
        )
    }
}

/**
 * Serializes access to one ecCodes API delegate.
 *
 * The vendored M1 ecCodes bundle is built without `ENABLE_ECCODES_THREADS`, so configuration and
 * decode calls must not overlap even when separate engine/session instances are used concurrently.
 */
internal class SerializedEcCodesNativeApi(
    private val delegate: EcCodesNativeApi,
    private val lock: Any = Any(),
) : EcCodesNativeApi {
    override fun decodeSynop(payload: ByteArray): NativeSynopMessage = synchronized(lock) {
        delegate.decodeSynop(payload)
    }

    override fun configureDefinitions(definitionsPath: String) {
        synchronized(lock) {
            delegate.configureDefinitions(definitionsPath)
        }
    }

    override fun decode(
        payload: ByteArray,
        maxMessages: Int,
        maxTotalValues: Int,
    ): Array<NativeGribMessage> = synchronized(lock) {
        delegate.decode(
            payload = payload,
            maxMessages = maxMessages,
            maxTotalValues = maxTotalValues,
        )
    }
}

// Used by the Android native session in :forecast:data.
@Suppress("unused")
object ProductionEcCodesNativeApi : EcCodesNativeApi by SerializedEcCodesNativeApi(
    delegate = BridgeEcCodesNativeApi,
)
