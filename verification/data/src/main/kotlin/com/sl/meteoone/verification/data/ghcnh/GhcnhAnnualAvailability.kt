package com.sl.meteoone.verification.data.ghcnh

import com.sl.meteoone.core.network.BoundedHttpsRequest
import com.sl.meteoone.core.network.BoundedHttpsResult
import com.sl.meteoone.core.network.BoundedHttpsTransport
import java.io.IOException
import java.io.StringReader
import java.net.URI
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.parsers.ParserConfigurationException
import org.w3c.dom.Element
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
    val builder = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = true
        isValidating = false
    }.newDocumentBuilder()
    builder.setEntityResolver { _, _ -> throw SAXException("External entity forbidden") }
    builder.setErrorHandler(object : DefaultHandler() {
        override fun error(e: SAXParseException) { throw e }
        override fun fatalError(e: SAXParseException) { throw e }
    })
    val root = builder.parse(InputSource(StringReader(xml))).documentElement
    require(root.localName == "ListBucketResult" && root.namespaceURI == S3_NAMESPACE)
    require(root.singleField("Name") == "noaa-ghcnh-pds")
    require(root.singleField("Prefix") == keyPrefix)
    val count = root.singleField("KeyCount").toIntOrNull()
    require(count != null && count in 0..MAX_KEYS)
    val truncated = when (root.singleField("IsTruncated")) {
        "true" -> true
        "false" -> false
        else -> throw IllegalArgumentException("Invalid list truncation flag")
    }
    val contents = root.getElementsByTagNameNS(S3_NAMESPACE, "Contents")
    require(contents.length == count)
    val ids = LinkedHashSet<String>()
    val pattern = Regex("hourly/access/by-year/$year/psv/GHCNh_([A-Z0-9]{3}[A-Za-z0-9_-]{8})_$year\\.psv")
    for (index in 0 until contents.length) {
        val element = contents.item(index) as Element
        require(element.parentNode == root)
        val key = element.singleField("Key")
        require(key.startsWith(keyPrefix))
        val id = pattern.matchEntire(key)?.groupValues?.get(1)
            ?: throw IllegalArgumentException("Invalid annual object key")
        require(ids.add(id))
    }
    return AnnualListing(ids, truncated)
}

private fun Element.singleField(name: String): String {
    val fields = getElementsByTagNameNS(S3_NAMESPACE, name)
    require(fields.length == 1 && fields.item(0).parentNode == this)
    return fields.item(0).textContent
}
