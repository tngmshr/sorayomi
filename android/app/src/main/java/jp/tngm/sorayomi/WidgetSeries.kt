package jp.tngm.sorayomi

import java.time.LocalDateTime
import java.time.temporal.ChronoUnit

internal data class WidgetHour(val temperature: Double?, val code: Int, val daylight: Boolean)

internal data class TemperatureSeries(
    val start: LocalDateTime,
    val future: List<WidgetHour?>,
    val past: List<WidgetHour?>,
    val highest: IndexedValue<Double>?,
    val lowest: IndexedValue<Double>?,
)

internal fun temperatureSeries(hours: Map<LocalDateTime, WidgetHour>, now: LocalDateTime): TemperatureSeries {
    val start = now.truncatedTo(ChronoUnit.HOURS)
    val future = (0L..24L).map { hours[start.plusHours(it)] }
    val past = (0L..24L).map { hours[start.minusHours(24).plusHours(it)] }
    val valid = future.mapIndexedNotNull { index, hour ->
        hour?.temperature?.takeIf(Double::isFinite)?.let { IndexedValue(index, it) }
    }
    return TemperatureSeries(start, future, past, valid.maxByOrNull { it.value }, valid.minByOrNull { it.value })
}

internal fun rainBand(
    now: LocalDateTime,
    quarterHour: Map<LocalDateTime, Double>,
    hourly: Map<LocalDateTime, Double>,
): List<Double?> {
    val anchor = now.truncatedTo(ChronoUnit.HOURS).plusMinutes((now.minute / 15 * 15).toLong())
    // 積算値は時刻で終わる区間の量。描画用にすべて mm/h に換算する。
    return (-3L..12L).map { offset ->
        val end = anchor.plusMinutes(offset * 15)
        val hourlyEnd = end.plusMinutes(59).truncatedTo(ChronoUnit.HOURS)
        quarterHour[end]?.takeIf { it.isFinite() && it >= 0 }?.times(4)
            ?: hourly[hourlyEnd]?.takeIf { it.isFinite() && it >= 0 }
    }
}
