package jp.tngm.sorayomi

import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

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

internal data class RainBar(val start: Int, val end: Int, val rate: Double?, val near: Boolean)

internal data class RainTimeline(val now: LocalDateTime, val bars: List<RainBar>, val wetNow: Boolean) {
    fun summary(hours: Int = 14): String {
        val period = bars.takeWhile { it.start < hours * 60 }
        if (period.none { it.rate != null }) return "降水データなし"
        val wet = period.indexOfFirst { it.rate != null && it.rate >= if (it.near) 0.4 else 0.1 }
        if (wetNow) return "いま雨の予報"
        if (wet < 0) return if (period.any { it.rate == null }) "一部の時間帯は降水データなし"
            else "この先${hours}時間は雨の心配は小さめ"
        val bar = period[wet]
        if (bar.start == 0) return "まもなく雨の可能性"
        val time = now.plusMinutes(bar.start.toLong())
        val clock = time.format(DateTimeFormatter.ofPattern("H:mm", Locale.JAPAN))
        val date = if (time.toLocalDate() > now.toLocalDate()) "明日" else ""
        if (!bar.near) return "$date${time.hour}時台に雨の可能性"
        val message = if (period.take(wet).all { it.rate != null }) "ごろ降り始めそう" else "ごろに雨の可能性"
        return "$date$clock$message"
    }
}

internal fun rainTimeline(
    reference: LocalDateTime,
    quarterHour: Map<LocalDateTime, Double>,
    hourly: Map<LocalDateTime, Double>,
    wetNow: Boolean,
): RainTimeline {
    val now = reference.truncatedTo(ChronoUnit.MINUTES)
    val nearEnd = now.plusHours(2)
    val end = nearEnd.plusHours(12)
    val anchor = now.withMinute(now.minute / 15 * 15)
    val bars = buildList {
        fun addPeriod(start: LocalDateTime, finish: LocalDateTime, amount: Double?, near: Boolean) {
            val a = ChronoUnit.MINUTES.between(now, start).toInt()
            val b = ChronoUnit.MINUTES.between(now, finish).toInt()
            add(RainBar(a, b, amount?.takeIf { it.isFinite() && it >= 0 }?.times(if (near) 4 else 1), near))
        }
        var mark = anchor
        while (mark < nearEnd) {
            val next = mark.plusMinutes(15)
            addPeriod(maxOf(now, mark), minOf(nearEnd, next), quarterHour[next], near = true)
            mark = next
        }
        mark = nearEnd.truncatedTo(ChronoUnit.HOURS)
        while (mark < end) {
            val next = mark.plusHours(1)
            addPeriod(maxOf(nearEnd, mark), minOf(end, next), hourly[next], near = false)
            mark = next
        }
    }
    return RainTimeline(now, bars, wetNow)
}
