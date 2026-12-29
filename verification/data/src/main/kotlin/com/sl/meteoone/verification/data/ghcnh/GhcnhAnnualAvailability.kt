package com.sl.meteoone.verification.data.ghcnh

import com.sl.meteoone.core.network.BoundedHttpsRequest
import com.sl.meteoone.core.network.BoundedHttpsResult
import com.sl.meteoone.core.network.BoundedHttpsTransport
import java.io.IOException
import java.io.StringReader
import java.net.URI
import javax.xml.parsers.SAXParserFactory
import javax.xml.parsers.ParserConfigurationException
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.SAXParseException
import org.xml.sax.helpers.DefaultHandler

private const val MAX_LIST_REQUESTS = 8
private const val MAX_LIST_BYTES = 512L * 1024L
private const val MAX_KEYS = 1000
private const val S3_NAMESPACE = "http://s3.amazonaws.com/doc/2006-03-01/"
private val PREFIX_PATTERN = Regex("[A-Z0-9]{3}")

internal class GhcnhAnnualAvailability(
    private val transport: BoundedHttpsTransport,
    private val onIssue: (GhcnhDiagnosticIssue) -> Unit,
) {
    fun prioritize(
        ranked: List<GhcnhStationCandidate>,
        years: IntRange,
    ): List<GhcnhStationCandidate> {
        require(!years.isEmpty() && years.first >= 1790 && years.last <= 9999 && years.last - years.first <= 1)
        val prefixes = ranked.map { it.station.stationId.take(3) }.distinct().take(MAX_LIST_REQUESTS)
        val listings = mutableMapOf<Pair<String, Int>, AnnualListing>()
        var attempts = 0
        listLoop@ for (year in years.reversed()) {
            for (prefix in prefixes) {
                if (attempts++ >= MAX_LIST_REQUESTS) break@listLoop
                val listing = fetch(prefix, year) ?: break@listLoop
                listings[prefix to year] = listing
            }
        }

        return ranked.sortedBy { candidate ->
            val id = candidate.station.stationId
            val stationLists = years.map { listings[id.take(3) to it] }
            when {
                stationLists.any { it != null && id in it.stationIds } -> 0
                stationLists.all { it != null && !it.truncated } -> 2
                else -> 1
            }
        }
    }

    private fun fetch(prefix: String, year: Int): AnnualListing? {
        val keyPrefix = annualKeyPrefix(prefix, year)
        val uri = URI.create(
            "https://${GhcnhEndpoint.NODD.host}/?list-type=2&prefix=$keyPrefix&max-keys=$MAX_KEYS",
        )
        val body = when (val result = transport.newCall(BoundedHttpsRequest(uri, MAX_LIST_BYTES)).execute()) {
            is BoundedHttpsResult.Failure -> {
                onIssue(result.toGhcnhIssue(GhcnhDiagnosticStage.AVAILABILITY_DOWNLOAD).copy(endpoint = GhcnhEndpoint.NODD))
                return null
            }
            is BoundedHttpsResult.Success -> {
                if (result.response.statusCode != 200) {
                    onIssue(ghcnhHttpIssue(GhcnhDiagnosticStage.AVAILABILITY_DOWNLOAD, result.response.statusCode)
                        .copy(endpoint = GhcnhEndpoint.NODD))
                    return null
                }
                result.response.body
            }
        }
        return try {
            require(body.size.toLong() <= MAX_LIST_BYTES)
            parseAnnualListing(body, prefix, year)
        } catch (_: IllegalArgumentException) {
            invalidListing()
        } catch (_: IOException) {
            invalidListing()
        } catch (_: SAXException) {
            invalidListing()
        } catch (_: ParserConfigurationException) {
            invalidListing()
        }
    }

    private fun invalidListing(): AnnualListing? {
        onIssue(GhcnhDiagnosticIssue(
            GhcnhDiagnosticStage.AVAILABILITY_PARSE,
            GhcnhDiagnosticReason.INVALID_DATA,
            endpoint = GhcnhEndpoint.NODD,
        ))
        return null
    }
}

internal data class AnnualListing(val stationIds: Set<String>, val truncated: Boolean)

private fun annualKeyPrefix(prefix: String, year: Int): String {
    require(PREFIX_PATTERN.matches(prefix) && year in 1790..9999)
    return "hourly/access/by-year/$year/psv/GHCNh_$prefix"
}

internal fun parseAnnualListing(body: ByteArray, prefix: String, year: Int): AnnualListing {
    val keyPrefix = annualKeyPrefix(prefix, year)
    require(body.size.toLong() <= MAX_LIST_BYTES)
    val xml = decodeObservationUtf8(body).removePrefix("\uFEFF")
    require("<!" !in xml && '\u0000' !in xml)
    val handler = AnnualListingHandler(keyPrefix, year)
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
    return handler.result()
}

private class AnnualListingHandler(
    private val keyPrefix: String,
    year: Int,
) : DefaultHandler() {
    private val keyPattern = Regex("hourly/access/by-year/$year/psv/GHCNh_([A-Z0-9]{3}[A-Za-z0-9_-]{8})_$year\\.psv")
    private val stack = ArrayList<String>(6)
    private val fields = mutableMapOf<String, String>()
    private val ids = LinkedHashSet<String>()
    private var contents = 0
    private var contentKey: String? = null
    private var capture: String? = null
    private val value = StringBuilder()

    override fun startElement(uri: String, localName: String, qName: String, attributes: Attributes) {
        require(uri == S3_NAMESPACE && stack.size < 6 && capture == null)
        if (stack.isEmpty()) require(localName == "ListBucketResult")
        if (stack.size == 1 && localName == "Contents") {
            require(++contents <= MAX_KEYS)
            contentKey = null
        }
        if (stack.size == 1 && localName in setOf("Name", "Prefix", "KeyCount", "IsTruncated") ||
            stack.size == 2 && stack.last() == "Contents" && localName == "Key"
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
            if (localName == "Key") {
                require(contentKey == null)
                contentKey = text
            } else {
                require(fields.put(localName, text) == null)
            }
            capture = null
        }
        if (stack.size == 2 && localName == "Contents") {
            val key = requireNotNull(contentKey)
            require(key.startsWith(keyPrefix))
            val id = keyPattern.matchEntire(key)?.groupValues?.get(1)
                ?: throw IllegalArgumentException("Invalid annual object key")
            require(ids.add(id))
        }
        stack.removeAt(stack.lastIndex)
    }

    override fun error(e: SAXParseException) { throw e }
    override fun fatalError(e: SAXParseException) { throw e }

    fun result(): AnnualListing {
        require(stack.isEmpty())
        require(fields["Name"] == "noaa-ghcnh-pds" && fields["Prefix"] == keyPrefix)
        require(fields["KeyCount"]?.toIntOrNull() == contents && ids.size == contents)
        val truncated = when (fields["IsTruncated"]) {
            "true" -> true
            "false" -> false
            else -> throw IllegalArgumentException("Invalid list truncation flag")
        }
        return AnnualListing(ids, truncated)
    }
}
