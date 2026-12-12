package jp.tngm.sorayomi

import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.ZonedDateTime

internal val widgetRadarRefreshInterval = Duration.ofMinutes(30).toMillis()

internal fun shouldRefreshRadar(now: Long, fetched: Long, force: Boolean, failed: Boolean, hasCache: Boolean): Boolean =
    force || failed || !hasCache || fetched == 0L || now - fetched !in 0 until widgetRadarRefreshInterval

internal fun isWidgetStale(now: Long, fetched: Long): Boolean =
    fetched > 0 && (now < fetched || now - fetched > Duration.ofHours(2).toMillis())

internal fun isForecastOlderThan(now: Long, fetched: Long, maxAgeMs: Long): Boolean =
    fetched <= 0L || now < fetched || now - fetched >= maxAgeMs

internal fun rainSentKey(placeKey: String) = "rainSent:$placeKey"

internal fun rainCooldownPassed(now: Long, sent: Long): Boolean =
    sent == 0L || now < sent || now - sent >= Duration.ofHours(3).toMillis()

internal fun notificationWindowStart(now: Instant, time: LocalTime): ZonedDateTime {
    val local = now.atZone(japanZone)
    val today = local.toLocalDate().atTime(time).atZone(japanZone)
    val previous = today.minusDays(1)
    return when {
        local < previous.plusHours(3) -> previous
        local >= today.plusHours(3) -> today.plusDays(1)
        else -> today
    }
}

internal fun notificationDate(now: Instant, time: LocalTime = LocalTime.of(18, 0)): String? {
    val start = notificationWindowStart(now, time)
    return start.toLocalDate().toString().takeIf { now >= start.toInstant() }
}
