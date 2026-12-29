package com.sl.meteoone.verification.data.wis2

import com.sl.meteoone.core.network.BoundedHttpsRequest
import com.sl.meteoone.core.network.BoundedHttpsResult
import com.sl.meteoone.core.network.BoundedHttpsTransport
import java.io.StringReader
import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale
import javax.xml.parsers.SAXParserFactory
import javax.xml.parsers.ParserConfigurationException
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import org.xml.sax.helpers.DefaultHandler
import java.io.IOException

private const val CACHE_HOST = "wis2globalcache.s3.us-east-1.amazonaws.com"
private const val S3_NAMESPACE = "http://s3.amazonaws.com/doc/2006-03-01/"
private const val MAX_LIST_BYTES = 128L * 1024
private const val MAX_OBJECT_BYTES = 4L * 1024
private const val MAX_KEYS = 100
private val STATION_ID = Regex("[0-9]{5}")
private const val VARIANT_PATTERN = "(?:_[0-9]{8}T[0-9]{6}Z)?-[0-9]{10}\\.0"
private val VARIANT = Regex(VARIANT_PATTERN)
private val DAY_FORMAT = DateTimeFormatter.BASIC_ISO_DATE
private val TIME_FORMAT = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss", Locale.ROOT)
    .withResolverStyle(ResolverStyle.STRICT)

internal enum class Wis2SynopCentre(val path: String) {
    ROSHYDROMET("ru-roshydromet"),
    BELGIDROMET("by-belgidromet"),
    IRIMO("ir-irimo"),
}

internal data class Wis2SynopStation(val centre: Wis2SynopCentre, val wmoId: String) {
    init { require(STATION_ID.matches(wmoId)) }

    val wigosId: String get() = "0-20000-0-$wmoId"
    private val keyBase: String
        get() = "data/${centre.path}/data/core/weather/surface-based-observations/synop/WIGOS_${wigosId}_"

    fun dayPrefix(day: LocalDate): String {
        require(day.year in 1900..9999)
        return keyBase + DAY_FORMAT.format(day)
    }

    fun objectKey(observedAt: Instant, variant: String = ""): String {
        require(variant.isEmpty() || VARIANT.matches(variant))
        val utc = observedAt.atOffset(ZoneOffset.UTC)
        require(utc.year in 1900..9999 && utc.nano == 0)
        return keyBase + TIME_FORMAT.format(utc) + variant + ".bufr4"
    }
}

internal data class Wis2SynopObject(
    val station: Wis2SynopStation,
    val namedTime: Instant,
    val bytes: Int,
    val variant: String = "",
) {
    init {
        require(bytes.toLong() in 12..MAX_OBJECT_BYTES)
        station.objectKey(namedTime, variant)
    }
}

internal enum class Wis2ReadFailure { TRANSPORT, HTTP_STATUS, INVALID_DATA, INCOMPLETE_LIST }

internal sealed interface Wis2ReadResult<out T> {
    data class Available<T>(val value: T) : Wis2ReadResult<T>
    data class Unavailable(val reason: Wis2ReadFailure, val httpStatus: Int? = null) : Wis2ReadResult<Nothing>
}

/** Public station/day queries only. Listed object keys are validated and reconstructed, never followed as URLs. */
internal class Wis2SynopSource(private val transport: BoundedHttpsTransport) {
    fun listDay(station: Wis2SynopStation, day: LocalDate): Wis2ReadResult<List<Wis2SynopObject>> {
        val prefix = station.dayPrefix(day)
        val uri = URI.create("https://$CACHE_HOST/?list-type=2&prefix=$prefix&max-keys=$MAX_KEYS")
        return when (val response = read(uri, MAX_LIST_BYTES)) {
            is Wis2ReadResult.Unavailable -> response
            is Wis2ReadResult.Available -> parseListing(response.value, station, day)
        }
    }

    fun fetch(ref: Wis2SynopObject): Wis2ReadResult<ByteArray> {
        val uri = URI.create("https://$CACHE_HOST/${ref.station.objectKey(ref.namedTime, ref.variant)}")
        return when (val response = read(uri, MAX_OBJECT_BYTES)) {
            is Wis2ReadResult.Unavailable -> response
            is Wis2ReadResult.Available -> {
                val body = response.value
                if (body.size != ref.bytes || !isSingleBufr4(body)) invalid() else response
            }
        }
    }

    private fun read(uri: URI, limit: Long): Wis2ReadResult<ByteArray> =
        when (val result = transport.newCall(BoundedHttpsRequest(uri, limit)).execute()) {
            is BoundedHttpsResult.Failure -> Wis2ReadResult.Unavailable(Wis2ReadFailure.TRANSPORT)
            is BoundedHttpsResult.Success -> {
                val response = result.response
                when {
                    response.statusCode != 200 -> Wis2ReadResult.Unavailable(Wis2ReadFailure.HTTP_STATUS, response.statusCode)
                    response.body.size.toLong() > limit -> invalid()
                    else -> Wis2ReadResult.Available(response.body)
                }
            }
        }

    private fun parseListing(
        body: ByteArray,
        station: Wis2SynopStation,
        day: LocalDate,
    ): Wis2ReadResult<List<Wis2SynopObject>> = try {
        val xml = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(body)).toString().removePrefix("\uFEFF")
        require("<!" !in xml && '\u0000' !in xml)
        val handler = ListingHandler(station.dayPrefix(day))
        val reader = SAXParserFactory.newInstance().apply {
            isNamespaceAware = true
            isValidating = false
        }.newSAXParser().xmlReader
        reader.setFeature("http://xml.org/sax/features/external-general-entities", false)
        reader.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        reader.entityResolver = org.xml.sax.EntityResolver { _, _ -> throw SAXException("External entity forbidden") }
        reader.contentHandler = handler
        reader.errorHandler = handler
        reader.parse(InputSource(StringReader(xml)))
        val (entries, truncated) = handler.result()
        if (truncated) {
            Wis2ReadResult.Unavailable(Wis2ReadFailure.INCOMPLETE_LIST)
        } else {
            val prefix = station.dayPrefix(day)
            val pattern = Regex(Regex.escape(prefix) + "(T[0-9]{6})($VARIANT_PATTERN)?\\.bufr4")
            val temporary = Regex(Regex.escape(prefix) + "T[0-9]{6}(\\.[0-9]{1,12})")
            val objects = entries.mapNotNull { (key, size) ->
                val match = pattern.matchEntire(key)
                if (match == null) {
                    // Temporary object names observed in the public cache are not complete BUFR objects.
                    require(temporary.matches(key))
                    null
                } else {
                    val time = LocalDateTime.parse(DAY_FORMAT.format(day) + match.groupValues[1], TIME_FORMAT)
                        .toInstant(ZoneOffset.UTC)
                    val variant = match.groupValues[2]
                    require(key == station.objectKey(time, variant))
                    Wis2SynopObject(station, time, size, variant)
                }
            }.sortedWith(compareBy<Wis2SynopObject> { it.namedTime }.thenBy { it.variant })
            // Same-time revisions remain distinct transport objects. They must be resolved
            // against decoded evidence before a single observation is admitted.
            Wis2ReadResult.Available(objects)
        }
    } catch (_: IllegalArgumentException) {
        invalid()
    } catch (_: java.time.DateTimeException) {
        invalid()
    } catch (_: IOException) {
        invalid()
    } catch (_: SAXException) {
        invalid()
    } catch (_: ParserConfigurationException) {
        invalid()
    }

    private fun invalid() = Wis2ReadResult.Unavailable(Wis2ReadFailure.INVALID_DATA)
}


private class ListingHandler(private val prefix: String) : DefaultHandler() {
    private val stack = ArrayList<String>(6)
    private val fields = mutableMapOf<String, String>()
    private val entries = linkedMapOf<String, Int>()
    private var contents = 0
    private var key: String? = null
    private var size: Int? = null
    private var capture: String? = null
    private val value = StringBuilder()

    override fun startElement(uri: String, localName: String, qName: String, attributes: Attributes) {
        require(uri == S3_NAMESPACE && stack.size < 6 && capture == null)
        if (stack.isEmpty()) require(localName == "ListBucketResult")
        if (stack.size == 1 && localName == "Contents") {
            require(++contents <= MAX_KEYS)
            key = null
            size = null
        }
        if (stack.size == 1 && localName in setOf("Prefix", "KeyCount", "IsTruncated") ||
            stack.size == 2 && stack.last() == "Contents" && localName in setOf("Key", "Size")
        ) {
            capture = localName
            value.setLength(0)
        }
        stack += localName
    }

    override fun characters(ch: CharArray, start: Int, length: Int) {
        if (capture != null) {
            require(value.length + length <= 512)
            value.appendRange(ch, start, start + length)
        }
    }

    override fun endElement(uri: String, localName: String, qName: String) {
        require(stack.lastOrNull() == localName)
        if (capture == localName) {
            val text = value.toString()
            when (localName) {
                "Key" -> {
                    require(key == null)
                    key = text
                }
                "Size" -> {
                    require(size == null)
                    size = text.toInt()
                    require(requireNotNull(size) >= 0)
                }
                else -> require(fields.put(localName, text) == null)
            }
            capture = null
        }
        if (stack.size == 2 && localName == "Contents") {
            val objectKey = requireNotNull(key)
            require(objectKey.startsWith(prefix))
            require(entries.put(objectKey, requireNotNull(size)) == null)
        }
        stack.removeAt(stack.lastIndex)
    }

    override fun error(e: SAXParseException) { throw e }
    override fun fatalError(e: SAXParseException) { throw e }

    fun result(): Pair<Map<String, Int>, Boolean> {
        require(stack.isEmpty())
        require(fields["Prefix"] == prefix && fields["KeyCount"]?.toIntOrNull() == contents)
        require(entries.size == contents)
        val truncated = when (fields["IsTruncated"]) {
            "true" -> true
            "false" -> false
            else -> throw IllegalArgumentException("Invalid list truncation flag")
        }
        return entries.toMap() to truncated
    }
}

internal fun isSingleBufr4(body: ByteArray): Boolean {
    if (body.size.toLong() !in 12..MAX_OBJECT_BYTES) return false
    if (!body.copyOfRange(0, 4).contentEquals(byteArrayOf(66, 85, 70, 82)) || body[7] != 4.toByte()) return false
    val length = ((body[4].toInt() and 255) shl 16) or
        ((body[5].toInt() and 255) shl 8) or (body[6].toInt() and 255)
    return length == body.size && body.takeLast(4).all { it == 55.toByte() }
}
