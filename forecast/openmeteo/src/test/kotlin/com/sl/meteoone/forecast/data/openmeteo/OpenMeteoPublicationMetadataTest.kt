package com.sl.meteoone.forecast.data.openmeteo

import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OpenMeteoPublicationMetadataTest {
    private val now = Instant.parse("2026-12-16T04:50:00Z")
    private val run = Instant.parse("2026-12-16T00:00:00Z").epochSecond

    private fun payload(
        initial: Long = run,
        availability: Long = run + 12_678,
        interval: Long = 21_600,
    ) = """{"last_run_initialisation_time":$initial,"last_run_availability_time":$availability,"update_interval_seconds":$interval}""".toByteArray()

    @Test
    fun acceptsRecentAvailableAlignedCycleAfterConsistencyBuffer() {
        assertEquals(Instant.ofEpochSecond(run), OpenMeteoPublicationMetadata.availableRun(payload(), now))
    }

    @Test
    fun rejectsStaleFutureMalformedOrUnsettledMetadata() {
        val invalid = listOf(
            payload(initial = run - 172_800),
            payload(initial = run + 21_600),
            payload(initial = run + 1),
            payload(availability = run - 1),
            payload(availability = now.epochSecond - 599),
            payload(availability = now.epochSecond + 1),
            payload(interval = 10_800),
            """{"last_run_initialisation_time":"$run"}""".toByteArray(),
            "not JSON".toByteArray(),
            ByteArray(32_769),
        )
        invalid.forEach { assertNull(OpenMeteoPublicationMetadata.availableRun(it, now)) }
    }
}
