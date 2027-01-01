package jp.tngm.sorayomi

import java.time.DayOfWeek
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
    val snow: Double? = null,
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
    return (count - 1 downTo 0).map { index ->
        val value = bottom + index * chosenStep
        if (value == 0.0) 0.0 else value
    }
}

internal fun formatHourRain(mm: Double?): String? =
    mm?.takeIf { it.isFinite() && it >= 0.5 }?.let { "${it.roundToInt()}mm" }

internal fun formatHourSnow(cm: Double?): String? =
    cm?.takeIf { it.isFinite() && it >= 0.5 }?.let { "${it.roundToInt()}cm" }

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

internal fun validAmount(value: Double?) = value?.takeIf { it.isFinite() && it >= 0 }

internal fun rainAmount(rain: Double?, showers: Double?): Double? {
    val steady = validAmount(rain) ?: return null
    val brief = validAmount(showers) ?: return null
    return validAmount(steady + brief)
}

// Open-Meteo の積算値の時刻は区間の終端。区間は始端を含み、終端を含まない。
internal fun periodStart(end: LocalDateTime, minutes: Long) = end.minusMinutes(minutes)

internal fun periodEnd(time: LocalDateTime, minutes: Long): LocalDateTime =
    time.truncatedTo(ChronoUnit.HOURS).plusMinutes((time.minute / minutes + 1) * minutes)

internal const val RADAR_CHART_MAX_RATE = 30.0

internal fun radarBarHeightFraction(rate: Double): Float {
    if (!rate.isFinite() || rate <= 0.0) return 0f
    return (sqrt(minOf(rate, RADAR_CHART_MAX_RATE)) / sqrt(RADAR_CHART_MAX_RATE)).toFloat()
}

internal data class RadarBar(
    val startMinute: Int,
    val endMinute: Int,
    val rainRate: Double?,
    val snowRate: Double?,
    val past: Boolean,
)

internal data class RadarBarChart(
    val bars: List<RadarBar>,
    val hourlyPop: Map<Int, Int>,
)

internal fun radarChartBars(
    reference: LocalDateTime,
    hourlyRain: Map<LocalDateTime, Double>,
    hourlySnow: Map<LocalDateTime, Double>,
    hourlyPop: Map<LocalDateTime, Double> = emptyMap(),
): RadarBarChart {
    val now = reference.truncatedTo(ChronoUnit.MINUTES)
    val windowStart = now.minusHours(1)
    val windowEnd = now.plusHours(3)
    val bars = mutableListOf<RadarBar>()

    fun appendSplit(from: LocalDateTime, finish: LocalDateTime, rainRate: Double?, snowRate: Double?) {
        if (from >= finish) return
        if (from < now && finish > now) {
            bars += RadarBar(
                ChronoUnit.MINUTES.between(now, from).toInt(),
                0,
                rainRate,
                snowRate,
                past = true,
            )
            bars += RadarBar(
                0,
                ChronoUnit.MINUTES.between(now, finish).toInt(),
                rainRate,
                snowRate,
                past = false,
            )
        } else {
            bars += RadarBar(
                ChronoUnit.MINUTES.between(now, from).toInt(),
                ChronoUnit.MINUTES.between(now, finish).toInt(),
                rainRate,
                snowRate,
                past = finish <= now,
            )
        }
    }

    var cursor = windowStart
    while (cursor < windowEnd) {
        val hEnd = periodEnd(cursor, 60)
        val finish = minOf(windowEnd, hEnd)
        val hRain = validAmount(hourlyRain[hEnd])
        val hSnow = validAmount(hourlySnow[hEnd])
        appendSplit(cursor, finish, hRain, hSnow)
        cursor = finish
    }

    val pops = buildMap {
        for (h in 1..3) {
            val end = periodEnd(now.plusMinutes(h * 60L - 30L), 60)
            val pop = hourlyPop[end]?.takeIf { it.isFinite() && it in 0.0..100.0 }?.roundToInt()
            if (pop != null) put(h, pop)
        }
    }
    return RadarBarChart(bars, pops)
}

internal data class RainBar(
    val start: Int,
    val end: Int,
    val rate: Double?,
    val intervalStart: LocalDateTime? = null,
)

internal data class RainTimelineScale(val top: Double, val ticks: List<Double>)

internal fun rainTimelineScale(maxRate: Double?): RainTimelineScale {
    val rate = maxRate?.takeIf { it.isFinite() && it > 0.0 } ?: return RainTimelineScale(2.0, listOf(1.0, 2.0))
    val top = listOf(1.0, 2.0, 4.0, 6.0, 10.0, 20.0, 30.0, 50.0, 80.0, 100.0).firstOrNull { it >= rate }
        ?: (ceil(rate / 20.0) * 20.0)
    return RainTimelineScale(top, listOf(top / 2.0, top))
}

internal fun formatRainRate(rate: Double): String =
    if (rate >= 10.0) "${rate.roundToInt()}mm/h" else String.format(Locale.JAPAN, "%.1fmm/h", rate)

internal fun formatSnowRate(rate: Double): String =
    if (rate >= 10.0) "${rate.roundToInt()}cm/h" else String.format(Locale.JAPAN, "%.1fcm/h", rate)

internal fun formatScaleTick(value: Double): String =
    if (value == floor(value)) value.roundToInt().toString() else String.format(Locale.JAPAN, "%.1f", value)

internal fun rainTimelineAxisLabels(now: LocalDateTime, includeMid: Boolean = true): List<Pair<Int, String>> = buildList {
    add(0 to "${now.hour}時")
    if (includeMid) {
        add(300 to "${now.plusHours(5).hour}時")
        add(600 to "${now.plusHours(10).hour}時")
    } else {
        add(420 to "${now.plusHours(7).hour}時")
    }
    add(840 to "${now.plusHours(14).hour}時")
}

internal fun tomorrowUmbrellaTitle(placeName: String, probability: Double): String =
    "${placeName}の明日の降水確率 最大${probability.roundToInt()}%"

internal fun tomorrowUmbrellaMessage(rain: Double?, snow: Double?, probability: Double): String? {
    if (!probability.isFinite() || probability !in 70.0..100.0) return null
    val hasRain = rain != null && rain.isFinite() && rain >= 0.1
    val hasSnow = snow != null && snow.isFinite() && snow >= 0.5
    val pop = probability.roundToInt()
    val rainText = if (hasRain) String.format(Locale.JAPAN, "降水量 %.1fmm", rain) else null
    val snowText = if (hasSnow) String.format(Locale.JAPAN, "降雪量 %.1fcm", snow) else null
    return when {
        rainText != null && snowText != null -> "Open-Meteo の数値予報: 明日の降水確率 最大${pop}%（${rainText}・${snowText}）"
        snowText != null -> "Open-Meteo の数値予報: 明日の降水確率 最大${pop}%（${snowText}）"
        rainText != null -> "Open-Meteo の数値予報: 明日の降水確率 最大${pop}%（${rainText}）"
        else -> null
    }
}

internal data class RainTimeline(
    val now: LocalDateTime,
    val bars: List<RainBar>,
    val snow: List<RainBar> = emptyList(),
    val maxProbability: Int? = null,
) {
    fun maxRainRate(hours: Int = 14): Double? =
        bars.takeWhile { it.start < hours * 60 }.mapNotNull { it.rate }.maxOrNull()

    fun maxSnowRate(hours: Int = 14): Double? =
        snow.takeWhile { it.start < hours * 60 }.mapNotNull { it.rate }.maxOrNull()

    fun maxPrecipitationRate(hours: Int = 14): Double? {
        val limit = hours * 60
        val rainBars = bars.filter { it.start < limit }
        val snowBars = snow.filter { it.start < limit }
        var maxRate: Double? = null
        for (bar in rainBars) {
            val r = bar.rate
            val s = snowBars.filter { it.start < bar.end && it.end > bar.start }.mapNotNull { it.rate }.maxOrNull()
            val combined = when {
                r != null && s != null -> r + s
                r != null -> r
                s != null -> s
                else -> continue
            }
            if (maxRate == null || combined > maxRate) maxRate = combined
        }
        if (maxRate == null) {
            maxRate = snowBars.mapNotNull { it.rate }.maxOrNull()
        } else {
            val snowOnly = snowBars.mapNotNull { it.rate }.maxOrNull()
            if (snowOnly != null && snowOnly > maxRate) maxRate = snowOnly
        }
        return maxRate
    }

    fun timelineSummary(hours: Int = 14): String {
        val rainPeriod = bars.takeWhile { it.start < hours * 60 }
        val snowPeriod = snow.takeWhile { it.start < hours * 60 }
        val peakRain = maxRainRate(hours)?.takeIf { it >= 0.05 }
        val peakSnow = maxSnowRate(hours)?.takeIf { it >= 0.05 }
        return when {
            peakRain != null && peakSnow != null ->
                "${hours}時間最大 雨${formatRainRate(peakRain)}・雪${formatSnowRate(peakSnow)}"
            peakRain != null -> "${hours}時間の最大 ${formatRainRate(peakRain)}"
            peakSnow != null -> "${hours}時間の最大 雪${formatSnowRate(peakSnow)}"
            rainPeriod.none { it.rate != null } && snowPeriod.none { it.rate != null } -> "降水データなし"
            rainPeriod.any { it.rate == null } -> "一部データなし"
            maxProbability != null -> "降水確率 最大${maxProbability}%"
            else -> "${hours}時間の最大 0.0mm/h"
        }
    }
}

internal fun rainTimeline(
    reference: LocalDateTime,
    hourlyRain: Map<LocalDateTime, Double>,
    hourlySnow: Map<LocalDateTime, Double> = emptyMap(),
    maxProbability: Int? = null,
): RainTimeline {
    val now = reference.truncatedTo(ChronoUnit.MINUTES)
    val end = now.plusHours(14)
    fun buildBars(series: Map<LocalDateTime, Double>): List<RainBar> = buildList {
        var cursor = now
        while (cursor < end) {
            val hourEnd = periodEnd(cursor, 60)
            val finish = minOf(end, hourEnd)
            val start = periodStart(hourEnd, 60)
            val a = ChronoUnit.MINUTES.between(now, maxOf(cursor, start)).toInt()
            val b = ChronoUnit.MINUTES.between(now, finish).toInt()
            add(RainBar(a, b, validAmount(series[hourEnd]), start))
            cursor = finish
        }
    }
    return RainTimeline(now, buildBars(hourlyRain), buildBars(hourlySnow), maxProbability)
}

internal enum class DayWeatherKind(val key: String, val jp: String) {
    SUN("sun", "晴れ"),
    CLOUD("cloud", "くもり"),
    RAIN("rain", "雨"),
    SNOW("snow", "雪"),
}

internal data class DayWeather(
    val main: DayWeatherKind,
    val join: String?,
    val sub: DayWeatherKind?,
    val thunder: Boolean,
) {
    val label: String get() = if (join != null && sub != null) "${main.jp}${join}${sub.jp}" else main.jp
    val accessibilityLabel: String get() = if (thunder) "${label}、雷の可能性" else label
}

internal fun dayWeatherKind(code: Int?): DayWeatherKind? = when (code) {
    0, 1, 2 -> DayWeatherKind.SUN
    3, 45, 48 -> DayWeatherKind.CLOUD
    in 71..77, 85, 86 -> DayWeatherKind.SNOW
    in 51..67, in 80..82, in 95..99 -> DayWeatherKind.RAIN
    else -> null
}

internal fun dayWeather(codes: List<Int?>): DayWeather? {
    val padded = List(18) { index -> codes.getOrNull(index) }
    val kinds = padded.map(::dayWeatherKind)
    val totalValid = kinds.count { it != null }
    if (totalValid < 6) return null

    val thunder = padded.any { it != null && it in 95..99 }

    fun count(list: List<DayWeatherKind?>, kind: DayWeatherKind): Int = list.count { it == kind }

    fun halfSummary(slice: List<DayWeatherKind?>): DayWeatherKind? {
        val sun = count(slice, DayWeatherKind.SUN)
        val cloud = count(slice, DayWeatherKind.CLOUD)
        val rain = count(slice, DayWeatherKind.RAIN)
        val snow = count(slice, DayWeatherKind.SNOW)
        if (sun + cloud + rain + snow == 0) return null
        return if (rain + snow >= 3) {
            if (snow >= rain) DayWeatherKind.SNOW else DayWeatherKind.RAIN
        } else {
            if (sun >= cloud) DayWeatherKind.SUN else DayWeatherKind.CLOUD
        }
    }

    val rawFirst = halfSummary(kinds.subList(0, 9))
    val rawSecond = halfSummary(kinds.subList(9, 18))
    val first = rawFirst ?: rawSecond ?: return null
    val second = rawSecond ?: rawFirst ?: return null

    val sunAll = count(kinds, DayWeatherKind.SUN)
    val cloudAll = count(kinds, DayWeatherKind.CLOUD)
    val rainAll = count(kinds, DayWeatherKind.RAIN)
    val snowAll = count(kinds, DayWeatherKind.SNOW)

    fun isSky(kind: DayWeatherKind) = kind == DayWeatherKind.SUN || kind == DayWeatherKind.CLOUD

    if (isSky(first) && isSky(second) && (rainAll > 0 || snowAll > 0)) {
        val main = if (sunAll >= cloudAll) DayWeatherKind.SUN else DayWeatherKind.CLOUD
        val sub = if (snowAll >= rainAll) DayWeatherKind.SNOW else DayWeatherKind.RAIN
        return DayWeather(main, "一時", sub, thunder)
    }
    if (first != second) {
        return DayWeather(first, "のち", second, thunder)
    }
    if (isSky(first)) {
        val other = if (first == DayWeatherKind.SUN) DayWeatherKind.CLOUD else DayWeatherKind.SUN
        val otherCount = if (other == DayWeatherKind.SUN) sunAll else cloudAll
        return if (otherCount >= 4) DayWeather(first, "時々", other, thunder)
        else DayWeather(first, null, null, thunder)
    }
    val other = if (first == DayWeatherKind.RAIN) DayWeatherKind.SNOW else DayWeatherKind.RAIN
    val otherCount = if (other == DayWeatherKind.RAIN) rainAll else snowAll
    return if (otherCount >= 2) DayWeather(first, "時々", other, thunder)
    else DayWeather(first, null, null, thunder)
}

internal enum class DayIconKind { SUN, CLOUD, RAIN, SNOW, STORM, MISSING }

internal data class DayIconPlan(
    val main: DayIconKind,
    val join: String?,
    val sub: DayIconKind?,
    val extraStorm: Boolean = false,
)

private fun DayWeatherKind.toIcon(): DayIconKind = when (this) {
    DayWeatherKind.SUN -> DayIconKind.SUN
    DayWeatherKind.CLOUD -> DayIconKind.CLOUD
    DayWeatherKind.RAIN -> DayIconKind.RAIN
    DayWeatherKind.SNOW -> DayIconKind.SNOW
}

internal fun dayIconPlan(summary: DayWeather?, fallbackCode: Int): DayIconPlan {
    if (summary == null) {
        val fallback = if (fallbackCode in 95..99) DayIconKind.STORM
        else dayWeatherKind(fallbackCode)?.toIcon() ?: DayIconKind.MISSING
        return DayIconPlan(fallback, null, null, extraStorm = false)
    }
    var main = summary.main.toIcon()
    var sub = summary.sub?.toIcon()
    var extraStorm = false
    if (summary.thunder) {
        when {
            sub == DayIconKind.RAIN -> sub = DayIconKind.STORM
            main == DayIconKind.RAIN -> main = DayIconKind.STORM
            else -> extraStorm = true
        }
    }
    return DayIconPlan(main, summary.join, sub, extraStorm)
}

private fun dayOfWeekShortJp(dayOfWeek: DayOfWeek): String = when (dayOfWeek) {
    DayOfWeek.MONDAY -> "月"
    DayOfWeek.TUESDAY -> "火"
    DayOfWeek.WEDNESDAY -> "水"
    DayOfWeek.THURSDAY -> "木"
    DayOfWeek.FRIDAY -> "金"
    DayOfWeek.SATURDAY -> "土"
    DayOfWeek.SUNDAY -> "日"
}

private fun dayOfWeekLongJp(dayOfWeek: DayOfWeek): String = "${dayOfWeekShortJp(dayOfWeek)}曜日"

internal fun formatDayDate(date: LocalDate): String =
    "${date.monthValue}/${date.dayOfMonth}(${dayOfWeekShortJp(date.dayOfWeek)})"

internal fun formatDayTemp(value: Double, narrow: Boolean): String =
    if (value.isFinite()) "${value.roundToInt()}${if (narrow) "°" else "℃"}" else "―"

internal fun formatDayAccessibility(
    date: LocalDate,
    summary: DayWeather?,
    fallbackCode: Int,
    high: Double,
    low: Double,
    pop: Double,
): String {
    val dateText = "${date.monthValue}月${date.dayOfMonth}日 ${dayOfWeekLongJp(date.dayOfWeek)}"
    val weatherText = summary?.accessibilityLabel
        ?: weatherName(fallbackCode).substringAfter(' ', missingDelimiterValue = weatherName(fallbackCode)).trim()
    val highText = if (high.isFinite()) "最高${high.roundToInt()}度" else "最高不明"
    val lowText = if (low.isFinite()) "最低${low.roundToInt()}度" else "最低不明"
    val popText = if (pop.isFinite()) "降水確率${pop.roundToInt()}%" else "降水確率不明"
    return "$dateText、$weatherText、$highText、$lowText、$popText"
}

internal fun fourDayIconDp(widthDp: Float, heightDp: Float, compact: Boolean): Int {
    val byWidth = ((widthDp - 16f) / 4f - 6f).roundToInt()
    return if (compact) {
        minOf((heightDp - 44f).roundToInt(), byWidth).coerceIn(24, 34)
    } else {
        minOf((heightDp - 68f).roundToInt(), byWidth).coerceIn(36, 62)
    }
}
