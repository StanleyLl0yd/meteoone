package com.sl.meteoone.verification.data.ghcnh

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class GhcnhStationListParserTest {
    @Test
    fun parsesDocumentedFixedWidthMetadataAndMissingElevation() {
        val content = listOf(
            stationLine(
                id = "USW00094846",
                latitude = "41.9600",
                longitude = "-87.9317",
                elevation = "204.8",
                state = "IL",
                name = "CHICAGO OHARE INTL AP",
                gsn = "GSN",
                hcn = "HCN",
                wmo = "72530",
                icao = "KORD",
            ),
            stationLine(
                id = "RSM00026063",
                latitude = "59.9667",
                longitude = "30.3000",
                elevation = "-999.9",
                name = "ST PETERSBURG",
                wmo = "26063",
                icao = "ULLI",
            ),
        ).joinToString("\n")

        val stations = GhcnhStationListParser.parse(content)

        assertEquals(2, stations.size)
        with(stations[0]) {
            assertEquals("USW00094846", stationId)
            assertEquals(41.96, latitude)
            assertEquals(-87.9317, longitude)
            assertEquals(204.8, elevationMeters)
            assertEquals("IL", state)
            assertEquals("CHICAGO OHARE INTL AP", name)
            assertEquals(true, gsn)
            assertEquals(GhcnhClimateNetwork.HCN, hcnCrn)
            assertEquals("72530", wmoId)
            assertEquals("KORD", icao)
        }
        with(stations[1]) {
            assertNull(elevationMeters)
            assertNull(state)
            assertEquals(false, gsn)
            assertNull(hcnCrn)
            assertEquals("26063", wmoId)
            assertEquals("ULLI", icao)
        }
    }

    @Test
    fun parsesCurrentCountryCodeLayoutWithoutInventingIcao() {
        val content = listOf(
            "ACL000BARA9  17.5910  -61.8210    5.0 TX BARBUDA                                      AG",
            "USW00003812  35.4317  -82.5378  645.6 NC ASHEVILLE AP                           72315 US",
        ).joinToString("\n")
        val stations = GhcnhStationListParser.parse(content)
        assertEquals(listOf("ACL000BARA9", "USW00003812"), stations.map { it.stationId })
        assertNull(stations[0].wmoId)
        assertEquals("72315", stations[1].wmoId)
        stations.forEach { assertNull(it.icao) }
    }

    @Test
    fun malformedCountryAndLegacyIcaoRemainRejected() {
        val base = "USW00003812  35.4317  -82.5378  645.6 NC ASHEVILLE AP                           72315 "
        listOf("uS", "U1", "USA", "US  ", "U$1A").forEach { suffix ->
            assertFailsWith<IllegalArgumentException> {
                GhcnhStationListParser.parse(base + suffix)
            }
        }
    }

    @Test
    fun currentLayoutPreservesExactSafeIdsAndTreatsObservedUnusableOptionalValuesAsMissing() {
        val observed = "ACU55-00189  18.6000  -63.4700   10.0    SOMBRERO                                     AG"
        val station = GhcnhStationListParser.parse(observed).single()
        assertEquals("ACU55-00189", station.stationId)
        assertEquals(10.0, station.elevationMeters)
        assertNull(station.icao)
        listOf("open", "of", "unkno", "260", "resol", "400").forEach { wmo ->
            listOf("-999.0", "9999.0", "-999.9").forEach { elevation ->
                val row = stationLine(
                    id = "USUabc_d-12",
                    latitude = "35.4317",
                    longitude = "-82.5378",
                    elevation = elevation,
                    name = "PUBLIC FIXTURE",
                    wmo = wmo,
                ).take(86) + "US"
                val parsed = GhcnhStationListParser.parse(row).single()
                assertEquals("USUabc_d-12", parsed.stationId)
                assertNull(parsed.elevationMeters)
                assertNull(parsed.wmoId)
            }
        }
    }

    @Test
    fun unknownOptionalValuesAndMalformedLegacyMetadataRemainRejected() {
        fun row(elevation: String, wmo: String) = stationLine(
            id = "USW00003812",
            latitude = "35.4317",
            longitude = "-82.5378",
            elevation = elevation,
            name = "PUBLIC FIXTURE",
            wmo = wmo,
        )
        listOf(
            row("645.6", "BAD").take(86) + "US",
            row("9500.0", "72315").take(86) + "US",
            row("645.6", "unkno"),
            row("9999.0", "72315"),
        ).forEach { invalid ->
            assertFailsWith<IllegalArgumentException> { GhcnhStationListParser.parse(invalid) }
        }
    }

    @Test
    fun excludesObservedUnlocatableCurrentRowsWithoutGuessingCoordinatesOrLosingDuplicateChecks() {
        val invalid = listOf(
            "RUU71-00102 135.1170   48.8000 -999.9    CHABAROWKA                                   XX",
            "RUU71-00113 104.3670   52.2830 -999.9    IRKUTSK                                      XX",
        )
        val valid = "USW00003812  35.4317  -82.5378  645.6 NC ASHEVILLE AP                           72315 US"
        val stations = GhcnhStationListParser.parse((invalid + valid).joinToString("\n"))
        assertEquals(listOf("USW00003812"), stations.map { it.stationId })
        assertFailsWith<IllegalArgumentException> {
            GhcnhStationListParser.parse(invalid.joinToString("\n"))
        }
        assertFailsWith<IllegalArgumentException> {
            GhcnhStationListParser.parse((invalid + invalid.first() + valid).joinToString("\n"))
        }
        listOf(
            invalid.first().dropLast(2) + "RU",
            invalid.first().replace("135.1170", "195.1170"),
            invalid.first().replace("48.8000", "98.8000"),
        ).forEach { malformed ->
            assertFailsWith<IllegalArgumentException> {
                GhcnhStationListParser.parse("$malformed\n$valid")
            }
        }
    }

    @Test
    fun trailingOptionalMetadataMayBeAbsent() {
        val line = stationLine(
            id = "RSM00026063",
            latitude = "59.9667",
            longitude = "30.3000",
            elevation = "4.0",
            name = "ST PETERSBURG",
        ).trimEnd()

        val station = GhcnhStationListParser.parse(line).single()

        assertNull(station.wmoId)
        assertNull(station.icao)
    }

    @Test
    fun rejectsTruncatedDuplicateAndUnknownFlags() {
        assertFailsWith<IllegalArgumentException> {
            GhcnhStationListParser.parse("USW00094846")
        }

        val line = stationLine(
            id = "USW00094846",
            latitude = "41.9600",
            longitude = "-87.9317",
            elevation = "204.8",
            name = "CHICAGO OHARE INTL AP",
        )
        assertFailsWith<IllegalArgumentException> {
            GhcnhStationListParser.parse("$line\n$line")
        }

        assertFailsWith<IllegalArgumentException> {
            GhcnhStationListParser.parse(
                stationLine(
                    id = "USW00094846",
                    latitude = "41.9600",
                    longitude = "-87.9317",
                    elevation = "204.8",
                    name = "CHICAGO OHARE INTL AP",
                    gsn = "BAD",
                ),
            )
        }
    }

    @Test
    fun rejectsInvalidCoordinatesAndIdentifiers() {
        assertFailsWith<IllegalArgumentException> {
            GhcnhStationListParser.parse(
                stationLine(
                    id = "BAD ID     ",
                    latitude = "41.9600",
                    longitude = "-87.9317",
                    elevation = "204.8",
                    name = "BAD",
                ),
            )
        }
        assertFailsWith<IllegalArgumentException> {
            GhcnhStationListParser.parse(
                stationLine(
                    id = "USW00094846",
                    latitude = "91.0000",
                    longitude = "-87.9317",
                    elevation = "204.8",
                    name = "BAD",
                ),
            )
        }
    }

    private fun stationLine(
        id: String,
        latitude: String,
        longitude: String,
        elevation: String,
        state: String = "",
        name: String,
        gsn: String = "",
        hcn: String = "",
        wmo: String = "",
        icao: String = "",
    ): String {
        val chars = CharArray(90) { ' ' }
        put(chars, 0, 11, id)
        put(chars, 12, 20, latitude)
        put(chars, 21, 30, longitude)
        put(chars, 31, 37, elevation)
        put(chars, 38, 40, state)
        put(chars, 41, 71, name)
        put(chars, 72, 75, gsn)
        put(chars, 76, 79, hcn)
        put(chars, 80, 85, wmo)
        put(chars, 86, 90, icao)
        return chars.concatToString()
    }

    private fun put(
        chars: CharArray,
        start: Int,
        end: Int,
        value: String,
    ) {
        require(value.length <= end - start)
        value.forEachIndexed { index, char -> chars[start + index] = char }
    }
}
