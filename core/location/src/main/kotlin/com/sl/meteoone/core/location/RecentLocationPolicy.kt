package com.sl.meteoone.core.location

private const val MAX_RECENT_LOCATION_AGE_NANOS = 120_000_000_000L

internal fun isRecentLocationFix(fixNanos: Long, nowNanos: Long): Boolean =
    fixNanos > 0L && nowNanos >= fixNanos && nowNanos - fixNanos <= MAX_RECENT_LOCATION_AGE_NANOS
