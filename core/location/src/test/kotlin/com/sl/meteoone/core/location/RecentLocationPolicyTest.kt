package com.sl.meteoone.core.location

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RecentLocationPolicyTest {
    @Test
    fun acceptsOnlyRecentMonotonicFixes() {
        val now = 200_000_000_000L
        assertTrue(isRecentLocationFix(now, now))
        assertTrue(isRecentLocationFix(now - 120_000_000_000L, now))
        assertFalse(isRecentLocationFix(now - 120_000_000_001L, now))
        assertFalse(isRecentLocationFix(now + 1L, now))
        assertFalse(isRecentLocationFix(0L, now))
        assertFalse(isRecentLocationFix(-1L, now))
        assertFalse(isRecentLocationFix(1L, Long.MIN_VALUE))
        assertFalse(isRecentLocationFix(1L, Long.MAX_VALUE))
    }
}
