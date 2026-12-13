package jp.tngm.sorayomi

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal data class WidgetHour(
    val temperature: Double?,
    val code: Int,
    val daylight: Boolean,
    val rain: Double? = null,
    val precipitationProbability: Int? = null,
)

internal data class TemperatureSeries(
    val start: LocalDateTime,
    val future: List<WidgetHour?>,
    val past: List<WidgetHour?>,
    val highest: IndexedValue<Double>?,
    val lowest: IndexedValue<Double>?,
    val now: LocalDateTime = start,
)

internal fun temperatureSeries(hours: Map<LocalDateTime, WidgetHour>, now: LocalDateTime): TemperatureSeries {
    val start = now.truncatedTo(ChronoUnit.HOURS)
    val future = (0L..24L).map { hours[start.plusHours(it)] }
    val past = (0L..24L).map { hours[start.minusHours(24).plusHours(it)] }
    val valid = future.mapIndexedNotNull { index, hour ->
        hour?.temperature?.takeIf(Double::isFinite)?.let { IndexedValue(index, it) }
    }
    return TemperatureSeries(start, future, past, valid.maxByOrNull { it.value }, valid.minByOrNull { it.value }, now)
}

internal fun temperatureAxisTicks(minTemp: Double, maxTemp: Double): List<Double> {
    val safeMin = minOf(minTemp, maxTemp).takeIf(Double::isFinite) ?: 0.0
    val safeMax = maxOf(minTemp, maxTemp).takeIf(Double::isFinite) ?: 0.0
    fun countFor(step: Double, low: Double, high: Double): Int {
        val bottom = floor(low / step) * step
        val top = ceil(high / step) * step
        return ((top - bottom) / step).roundToInt() + 1
    }
    val chosenStep = listOf(2.0, 5.0, 10.0, 20.0).firstOrNull { step ->
        countFor(step, safeMin - 0.5, safeMax + 0.5) <= 5
    } ?: 20.0
    var bottom = floor(safeMin / chosenStep) * chosenStep
    var top = ceil(safeMax / chosenStep) * chosenStep
    var count = ((top - bottom) / chosenStep).roundToInt() + 1
    while (count < 3) {
        val extendUp = when {
            safeMin >= 0.0 && bottom == 0.0 -> true
            safeMax <= 0.0 && top == 0.0 -> false
            else -> (top - safeMax) < (safeMin - bottom)
        }
        if (extendUp) top += chosenStep else bottom -= chosenStep
        count++
    }
    if (count < 5) {
        if (bottom > 0.0 && bottom <= chosenStep) {
            bottom = 0.0
            count++
        } else if (top < 0.0 && -top <= chosenStep) {
            top = 0.0
            count++
        }
    }
    return (count - 1 downTo 0).map { index ->
        val value = bottom + index * chosenStep
        if (value == 0.0) 0.0 else value
    }
}

internal fun formatHourRain(mm: Double?): String? =
    mm?.takeIf { it.isFinite() && it >= 0.5 }?.let { "${it.roundToInt()}mm" }

internal fun formatHourProbability(pop: Int?): String? =
    pop?.takeIf { it in 0..100 }?.let { "$it%" }

internal fun widgetPerImageMaxPixels(uniqueSizes: Int, perImageCap: Int = 350_000, totalCap: Int = 700_000): Int =
    minOf(perImageCap, totalCap / uniqueSizes.coerceAtLeast(1))

internal fun widgetBitmapScale(density: Float, width: Int, height: Int, maxPixels: Int, quality: Float): Float {
    val target = (density * quality).coerceAtLeast(0.5f)
    val cap = maxOf(16_000f, maxPixels * quality * quality)
    return minOf(target, sqrt(cap / maxOf(1, width * height)))
}

internal fun dayPrecipitationMaximum(
    hourlyProbabilities: Map<LocalDateTime, Double>,
    date: LocalDate,
    dailyMaximum: Double,
): Double {
    val dayStart = date.atStartOfDay()
    val values = (0L..23L).map { hour ->
        hourlyProbabilities[dayStart.plusHours(hour + 1L)]?.takeIf { it in 0.0..100.0 }
    }
    val knownMax = values.filterNotNull().maxOrNull()
    if (values.all { it != null }) return checkNotNull(knownMax)
    val daily = dailyMaximum.takeIf { it.isFinite() && it in 0.0..100.0 } ?: return Double.NaN
    return if (knownMax != null) maxOf(knownMax, daily) else daily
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
        validAmount(quarterHour[end])?.times(4)
            ?: validAmount(hourly[periodEnd(end.minusMinutes(1), 60)])
    }
}

internal fun validAmount(value: Double?) = value?.takeIf { it.isFinite() && it >= 0 }

internal fun rainAmount(rain: Double?, showers: Double?): Double? {
    val steady = validAmount(rain) ?: return null
    val brief = validAmount(showers) ?: return null
    return validAmount(steady + brief)
}

// Open-Meteo の積算値の時刻は区間の終端。区間は始端を含み、終端を含まない。
internal fun periodStart(end: LocalDateTime, minutes: Long) = end.minusMinutes(minutes)

private fun periodEnd(time: LocalDateTime, minutes: Long) =
    time.truncatedTo(ChronoUnit.HOURS).plusMinutes((time.minute / minutes + 1) * minutes)

internal data class RainBar(
    val start: Int, val end: Int, val rate: Double?, val near: Boolean,
    val intervalStart: LocalDateTime? = null,
) {
    val wet get() = rate != null && rate >= if (near) 0.4 else 0.1
}

internal data class RainTimelineScale(val top: Double, val ticks: List<Double>)

internal fun rainTimelineScale(maxRate: Double?): RainTimelineScale {
    val rate = maxRate?.takeIf { it.isFinite() && it > 0.0 } ?: return RainTimelineScale(2.0, listOf(1.0, 2.0))
    val top = listOf(1.0, 2.0, 4.0, 6.0, 10.0, 20.0, 30.0, 50.0, 80.0, 100.0).firstOrNull { it >= rate }
        ?: (ceil(rate / 20.0) * 20.0)
    return RainTimelineScale(top, listOf(top / 2.0, top))
}

internal fun formatRainRate(rate: Double): String =
    if (rate >= 10.0) "${rate.roundToInt()}mm/h" else String.format(Locale.JAPAN, "%.1fmm/h", rate)

internal fun formatScaleTick(value: Double): String =
    if (value == floor(value)) value.roundToInt().toString() else String.format(Locale.JAPAN, "%.1f", value)

internal fun rainTimelineAxisLabels(now: LocalDateTime, includeMid: Boolean = true): List<Pair<Int, String>> = buildList {
    add(0 to "${now.hour}時")
    add(120 to "${now.plusHours(2).hour}時")
    if (includeMid) add(480 to "${now.plusHours(8).hour}時")
    add(840 to "${now.plusHours(14).hour}時")
}

internal data class RainTimeline(
    val now: LocalDateTime, val bars: List<RainBar>, val wetNow: Boolean,
    val snow: List<RainBar> = emptyList(), val snowNow: Boolean = false,
    val currentRainKnown: Boolean = true,
) {
    fun rainNotice(): String? {
        if (wetNow || !currentRainKnown) return null
        val first = bars.firstOrNull { it.start < 60 && it.wet } ?: return null
        return periodMessage(first, "雨", 1)
    }

    fun maxRainRate(hours: Int = 14): Double? =
        bars.takeWhile { it.start < hours * 60 }.mapNotNull { it.rate }.maxOrNull()

    fun summary(hours: Int = 14): String {
        val period = bars.takeWhile { it.start < hours * 60 }
        val firstRain = period.firstOrNull { it.wet }
        val firstSnow = snow.firstOrNull { it.start < hours * 60 && (it.rate ?: 0.0) > 0 }
        if ((wetNow || firstRain != null) && (snowNow || firstSnow != null)) return "この先${hours}時間に雨・雪の可能性"
        if (wetNow) return "いま雨の予報"
        if (snowNow) return "いま雪の予報"
        if (firstRain != null) return periodMessage(firstRain, "雨", hours)
        if (firstSnow != null) return periodMessage(firstSnow, "雪", hours)
        if (period.none { it.rate != null }) return "雨量データなし"
        if (period.any { it.rate == null }) return "一部の時間帯は雨量データなし"
        return "この先${hours}時間は雨の心配は小さめ"
    }

    fun timelineSummary(hours: Int = 14): String {
        val period = bars.takeWhile { it.start < hours * 60 }
        val firstRain = period.firstOrNull { it.wet }
        val firstSnow = snow.firstOrNull { it.start < hours * 60 && (it.rate ?: 0.0) > 0 }
        val peak = maxRainRate(hours)?.takeIf { it >= 0.05 }
        val peakText = peak?.let { "（最大 ${formatRainRate(it)}）" }.orEmpty()
        fun startLabel(bar: RainBar): String {
            val start = bar.intervalStart
            if (start == null || start <= now) return "いま"
            val date = if (start.toLocalDate() > now.toLocalDate()) "明日" else ""
            return "$date${start.hour}時ごろから"
        }
        if ((wetNow || firstRain != null) && (snowNow || firstSnow != null)) return "この先${hours}時間に雨・雪$peakText"
        if (wetNow) return "いま雨の予報$peakText"
        if (snowNow) return "いま雪の予報"
        if (firstRain != null) {
            val start = startLabel(firstRain)
            return if (start == "いま") "いま雨の予報$peakText" else "${start}雨$peakText"
        }
        if (firstSnow != null) {
            val start = startLabel(firstSnow)
            return if (start == "いま") "いま雪の予報" else "${start}雪"
        }
        if (period.none { it.rate != null }) return "雨量データなし"
        if (period.any { it.rate == null }) return "一部の時間帯は雨量データなし"
        return "この先${hours}時間 雨の予報なし"
    }

    private fun periodMessage(bar: RainBar, kind: String, hours: Int): String {
        val start = bar.intervalStart
        if (bar.near || start == null || start < now) {
            val window = if (bar.near) minOf(2, hours) else hours
            return "この先${window}時間に${kind}の可能性"
        }
        val date = if (start.toLocalDate() > now.toLocalDate()) "明日" else ""
        return "$date${start.hour}時台に${kind}の可能性"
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
    val bars = buildList {
        fun addPeriod(intervalEnd: LocalDateTime, minutes: Long, from: LocalDateTime, finish: LocalDateTime, amount: Double?) {
            val start = periodStart(intervalEnd, minutes)
            val a = ChronoUnit.MINUTES.between(now, maxOf(from, start)).toInt()
            val b = ChronoUnit.MINUTES.between(now, finish).toInt()
            add(RainBar(a, b, validAmount(amount)?.times(60.0 / minutes), minutes == 15L, start))
        }
        var cursor = now
        while (cursor < end) {
            val quarterEnd = periodEnd(cursor, 15)
            val hourEnd = periodEnd(cursor, 60)
            val quarter = validAmount(quarterHour[quarterEnd]).takeIf { cursor < nearEnd }
            val useQuarter = quarter != null
            val hour = validAmount(hourly[hourEnd])
            // 欠測の15分値は時間別で補う。次の15分値は引き続き優先する。
            val finish = minOf(end, if (cursor < nearEnd) minOf(nearEnd, quarterEnd) else hourEnd)
            if (useQuarter) addPeriod(quarterEnd, 15, cursor, finish, quarter)
            else addPeriod(hourEnd, 60, cursor, finish, hour)
            cursor = finish
        }
    }
    return RainTimeline(now, bars, wetNow)
}
