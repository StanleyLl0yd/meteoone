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
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.ParserConfigurationException
import org.w3c.dom.Element
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import java.io.IOException

private const val CACHE_HOST = "wis2globalcache.s3.us-east-1.amazonaws.com"
private const val S3_NAMESPACE = "http://s3.amazonaws.com/doc/2006-03-01/"
private const val MAX_LIST_BYTES = 128L * 1024
private const val MAX_OBJECT_BYTES = 64L * 1024
private const val MAX_KEYS = 100
private val STATION_ID = Regex("[0-9]{5}")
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

    fun objectKey(observedAt: Instant): String {
        val utc = observedAt.atOffset(ZoneOffset.UTC)
        require(utc.year in 1900..9999 && utc.nano == 0)
        return keyBase + TIME_FORMAT.format(utc) + ".bufr4"
    }
}

internal data class Wis2SynopObject(
    val station: Wis2SynopStation,
    val namedTime: Instant,
    val bytes: Int,
) {
    init {
        require(bytes.toLong() in 12..MAX_OBJECT_BYTES)
        station.objectKey(namedTime)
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
        val uri = URI.create("https://$CACHE_HOST/${ref.station.objectKey(ref.namedTime)}")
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
        val builder = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isValidating = false
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        }.newDocumentBuilder()
        builder.setEntityResolver { _, _ -> throw SAXException("External entity forbidden") }
        val root = builder.parse(InputSource(StringReader(xml))).documentElement
        require(root.namespaceURI == S3_NAMESPACE && root.localName == "ListBucketResult")
        val prefix = station.dayPrefix(day)
        require(root.field("Prefix") == prefix)
        val contents = root.children("Contents")
        require(contents.size <= MAX_KEYS && root.field("KeyCount").toInt() == contents.size)
        when (root.field("IsTruncated")) {
            "true" -> Wis2ReadResult.Unavailable(Wis2ReadFailure.INCOMPLETE_LIST)
            "false" -> {
                val pattern = Regex(Regex.escape(prefix) + "T[0-9]{6}\\.bufr4")
                val objects = contents.map { element ->
                    val key = element.field("Key")
                    require(pattern.matches(key))
                    val time = LocalDateTime.parse(key.substringAfterLast('_').removeSuffix(".bufr4"), TIME_FORMAT)
                        .toInstant(ZoneOffset.UTC)
                    require(time.atOffset(ZoneOffset.UTC).toLocalDate() == day && key == station.objectKey(time))
                    Wis2SynopObject(station, time, element.field("Size").toInt())
                }.sortedBy(Wis2SynopObject::namedTime)
                require(objects.map(Wis2SynopObject::namedTime).distinct().size == objects.size)
                Wis2ReadResult.Available(objects)
            }
            else -> invalid()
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

    private fun Element.children(name: String): List<Element> =
        (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }
            .filter { it.namespaceURI == S3_NAMESPACE && it.localName == name }

    private fun Element.field(name: String): String {
        val fields = children(name)
        require(fields.size == 1)
        val field = fields.single()
        require((0 until field.childNodes.length).none { field.childNodes.item(it) is Element })
        return field.textContent
    }

    private fun invalid() = Wis2ReadResult.Unavailable(Wis2ReadFailure.INVALID_DATA)
}

internal fun isSingleBufr4(body: ByteArray): Boolean {
    if (body.size.toLong() !in 12..MAX_OBJECT_BYTES) return false
    if (!body.copyOfRange(0, 4).contentEquals(byteArrayOf(66, 85, 70, 82)) || body[7] != 4.toByte()) return false
    val length = ((body[4].toInt() and 255) shl 16) or
        ((body[5].toInt() and 255) shl 8) or (body[6].toInt() and 255)
    return length == body.size && body.takeLast(4).all { it == 55.toByte() }
}
