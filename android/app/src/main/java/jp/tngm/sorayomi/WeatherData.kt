package jp.tngm.sorayomi

import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.IOException
import java.net.URL
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import kotlin.math.roundToInt

internal object WeatherData {
    fun get(url: String): String {
        val connection = URL(url).openConnection() as HttpsURLConnection
        return try {
            connection.connectTimeout = 10_000
            connection.readTimeout = 12_000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("Accept", "application/json")
            if (connection.responseCode != 200) throw IOException("HTTP ${connection.responseCode}")
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    fun forecast(place: WeatherPlace): NativeForecast {
        val data = get("https://api.open-meteo.com/v1/forecast?latitude=${place.lat}&longitude=${place.lon}" +
            "&timezone=auto&forecast_days=5&past_hours=24&forecast_hours=98&wind_speed_unit=ms" +
            "&current=temperature_2m,weather_code,is_day,rain,showers,snowfall,wind_speed_10m" +
            "&hourly=temperature_2m,weather_code,is_day,rain,showers,snowfall,precipitation_probability" +
            "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max,rain_sum,showers_sum,snowfall_sum" +
            "&minutely_15=rain,showers,snowfall&past_minutely_15=4&forecast_minutely_15=14")
        return NativeForecast.downloaded(JSONObject(data))
    }

    fun warnings(office: String, code: String): List<JmaWarning> =
        parseJmaWarnings(JSONTokener(get("https://www.jma.go.jp/bosai/warning/data/r8/$office.json")).nextValue(), code)
}

internal val japanZone: ZoneId = ZoneId.of("Asia/Tokyo")
private val widgetClock = DateTimeFormatter.ofPattern("HH:mm", Locale.JAPAN)

internal data class WidgetDay(
    val date: LocalDate,
    val code: Int,
    val high: Double,
    val low: Double,
    val rain: Double,
    val summary: DayWeather? = null,
)
internal data class SmallWeather(val temperature: String, val probability: String, val code: Int, val daylight: Boolean)

internal class NativeForecast(val data: JSONObject) {
    private val zone = ZoneId.of(data.getString("timezone"))
    private val current = data.getJSONObject("current")
    private val hourly = data.getJSONObject("hourly")
    private val daily = data.getJSONObject("daily")

    fun localTime(instant: Instant): LocalDateTime = LocalDateTime.ofInstant(instant, zone)

    fun widgetTime(): LocalDateTime? = parseTime(current.optString("time"))

    fun widgetCurrent(now: Instant? = null): String? {
        if (now != null) {
            val local = localTime(now)
            if (isCurrentStaleFor(local)) {
                val hourTime = local.truncatedTo(ChronoUnit.HOURS)
                val index = hourlyIndexAt(hourTime)
                val temp = index?.let { hourly.number("temperature_2m", it).takeIf(Double::isFinite) }
                if (temp != null) return "予報 ${String.format(Locale.JAPAN, "%.1f", temp)}℃（${hourTime.format(widgetClock)}）"
            }
        }
        val time = widgetTime() ?: return null
        val temperature = current.optDouble("temperature_2m").takeIf(Double::isFinite) ?: return null
        return "予報 ${String.format(Locale.JAPAN, "%.1f", temperature)}℃（${time.format(widgetClock)}）"
    }

    fun widgetDays(now: Instant): List<WidgetDay> {
        val start = localTime(now).toLocalDate()
        val hourlyProbs = hourly.timed { hourly.number("precipitation_probability", it) }
        val hourlyCodes = hourly.timed { index -> hourlyWeatherCode(index) }
        return (0L..3L).map { start.plusDays(it) }.map { date ->
            val index = todayIndex(date.toString()) ?: -1
            val dayCodes = (6L..23L).map { hour ->
                val time = date.atTime(hour.toInt(), 0)
                val code = hourlyCodes[time]?.takeIf { it >= 0 }
                // 量は0でも降水確率が高い時間は、快晴に見せずくもりとして数える。
                if (code in 0..2 && (hourlyProbs[time] ?: Double.NaN) >= 50.0) 3 else code
            }
            WidgetDay(
                date,
                dailyWeatherCode(index),
                daily.number("temperature_2m_max", index),
                daily.number("temperature_2m_min", index),
                dayPrecipitationMaximum(hourlyProbs, date, daily.number("precipitation_probability_max", index)),
                dayWeather(dayCodes),
            )
        }
    }

    fun widgetTemperatures(anchor: LocalDateTime): TemperatureSeries = temperatureSeries(hourly.timed { index ->
        val pop = hourly.number("precipitation_probability", index)
            .takeIf { it.isFinite() && it in 0.0..100.0 }?.roundToInt()
        WidgetHour(
            hourly.number("temperature_2m", index).takeIf(Double::isFinite),
            hourlyWeatherCode(index),
            hourly.optJSONArray("is_day")?.optInt(index, 1) != 0,
            rainAmount(hourly.number("rain", index), hourly.number("showers", index)),
            pop,
            validAmount(hourly.number("snowfall", index)),
        )
    }, anchor)

    private fun rainSeries(section: JSONObject?) = section?.timed { index ->
        rainAmount(section.number("rain", index), section.number("showers", index)) ?: Double.NaN
    }.orEmpty()

    private fun snowSeries(section: JSONObject?) =
        section?.timed { section.number("snowfall", it) }.orEmpty()

    fun radarBarChart(now: Instant): RadarBarChart {
        val minutes = data.optJSONObject("minutely_15")
        val local = localTime(now)
        val pops = hourly.timed { hourly.number("precipitation_probability", it) }
        return radarChartBars(
            local,
            rainSeries(minutes),
            snowSeries(minutes),
            rainSeries(hourly),
            snowSeries(hourly),
            pops,
        )
    }

    fun radarSummary(now: Instant): String {
        val local = localTime(now)
        val windowEnd = local.plusHours(3)
        val pops = hourly.timed { hourly.number("precipitation_probability", it) }
        val maxPop = pops.asSequence()
            .filter { (end, _) -> end > local && periodStart(end, 60) < windowEnd }
            .map { it.value }
            .filter { it.isFinite() && it in 0.0..100.0 }
            .maxOrNull()
            ?.roundToInt()
        val temps = mutableListOf<Double>()
        current.optDouble("temperature_2m").takeIf(Double::isFinite)?.let(temps::add)
        val hourlyTemps = hourly.timed { hourly.number("temperature_2m", it) }
        hourlyTemps.asSequence()
            .filter { (time, _) -> !time.isBefore(local.truncatedTo(ChronoUnit.HOURS)) && time <= windowEnd }
            .map { it.value }
            .filter(Double::isFinite)
            .forEach(temps::add)
        val cold = temps.any { it <= 2.0 }
        val snowCodes = setOf(71, 73, 75, 77, 85, 86)
        val hourlyCodes = hourly.timed { index -> hourlyWeatherCode(index) }
        val hasSnowCode = currentWeatherCode() in snowCodes ||
            hourlyCodes.asSequence()
                .filter { (time, _) -> !time.isBefore(local.truncatedTo(ChronoUnit.HOURS)) && time <= windowEnd }
                .any { it.value in snowCodes }
        val snowLikely = cold || hasSnowCode
        return rainTimeline(now).radarSummary(maxPop = maxPop, snowLikely = snowLikely, hours = 3)
    }

    fun rainTimeline(now: Instant): RainTimeline {
        val minutes = data.optJSONObject("minutely_15")
        val local = localTime(now)
        val fresh = widgetTime()?.let { local >= it && local < it.plusMinutes(30) } == true
        val currentRain = rainAmount(current.optDouble("rain"), current.optDouble("showers")).takeIf { fresh }
        val currentSnow = validAmount(current.optDouble("snowfall")).takeIf { fresh }
        val snowNow = (currentSnow ?: 0.0) > 0
        val snow = rainTimeline(local, snowSeries(minutes), snowSeries(hourly), wetNow = false).bars
        val windowEnd = local.plusHours(14)
        val maxProbability = hourly.timed { hourly.number("precipitation_probability", it) }.asSequence()
            .filter { (end, _) -> end > local && periodStart(end, 60) < windowEnd }
            .map { it.value }
            .filter { it.isFinite() && it in 0.0..100.0 }
            .maxOrNull()
            ?.roundToInt()
        return rainTimeline(local, rainSeries(minutes), rainSeries(hourly), wetNow = (currentRain ?: 0.0) >= 0.1)
            .copy(
                snow = snow,
                snowNow = snowNow,
                currentRainKnown = currentRain != null,
                currentSnowKnown = currentSnow != null,
                maxProbability = maxProbability,
            )
    }

    fun smallWeather(now: Instant): SmallWeather {
        val local = localTime(now)
        val probability = remainingProbability(local, local.toLocalDate().toString())
        val popText = if (probability.isFinite()) "${probability.roundToInt()}%" else "—"
        if (isCurrentStaleFor(local)) {
            val index = hourlyIndexAt(local.truncatedTo(ChronoUnit.HOURS))
            if (index != null) {
                val temp = hourly.number("temperature_2m", index).takeIf(Double::isFinite)
                if (temp != null) {
                    return SmallWeather(
                        degrees(temp), popText,
                        hourlyWeatherCode(index), hourly.optJSONArray("is_day")?.optInt(index, 1) != 0,
                    )
                }
            }
        }
        return SmallWeather(degrees(current.optDouble("temperature_2m")), popText,
            currentWeatherCode(), current.optInt("is_day", 1) != 0)
    }

    fun tomorrowUmbrella(now: Instant): String? {
        val index = todayIndex(localTime(now).toLocalDate().plusDays(1).toString()) ?: return null
        val rain = rainAmount(daily.number("rain_sum", index), daily.number("showers_sum", index))
        val snow = validAmount(daily.number("snowfall_sum", index))
        val probability = daily.number("precipitation_probability_max", index)
        return tomorrowUmbrellaMessage(rain, snow, probability)
    }

    fun widgetWeatherKnown(): Boolean = current.optInt("weather_code", -1) >= 0

    private fun JSONObject.number(key: String, index: Int) = optJSONArray(key)?.optDouble(index) ?: Double.NaN

    private fun hourlyIndexAt(time: LocalDateTime): Int? {
        val times = hourly.optJSONArray("time") ?: return null
        return (0 until times.length()).firstOrNull { parseTime(times.optString(it)) == time }
    }

    private fun isCurrentStaleFor(local: LocalDateTime): Boolean =
        widgetTime()?.let { !local.isBefore(it.plusMinutes(45)) } == true

    private fun hourlyWeatherCode(index: Int) = precipitationWeatherCode(
        hourly.optJSONArray("weather_code")?.optInt(index, -1) ?: -1,
        hourly.number("rain", index), hourly.number("showers", index), hourly.number("snowfall", index)
    )

    private fun currentWeatherCode() = precipitationWeatherCode(current.optInt("weather_code", -1),
        current.optDouble("rain"), current.optDouble("showers"), current.optDouble("snowfall"))

    private fun dailyWeatherCode(index: Int) = precipitationWeatherCode(daily.optJSONArray("weather_code")?.optInt(index, -1) ?: -1,
        daily.number("rain_sum", index), daily.number("showers_sum", index), daily.number("snowfall_sum", index))

    private fun <T> JSONObject.timed(value: (Int) -> T): Map<LocalDateTime, T> {
        val times = optJSONArray("time") ?: return emptyMap()
        return buildMap {
            for (index in 0 until times.length()) {
                val time = parseTime(times.optString(index)) ?: continue
                put(time, value(index))
            }
        }
    }

    private fun parseTime(value: String): LocalDateTime? = runCatching { LocalDateTime.parse(value) }.getOrNull()

    fun currentText(): String {
        val weather = weatherName(currentWeatherCode(), current.optInt("is_day") == 0)
        return "${degrees(current.optDouble("temperature_2m"))}  $weather"
    }

    fun cat(now: Instant, warning: Boolean): WeatherCat {
        val index = todayIndex(localTime(now).toLocalDate().toString()) ?: -1
        return catMood(
            code = currentWeatherCode(),
            high = daily.number("temperature_2m_max", index),
            wind = current.optDouble("wind_speed_10m"),
            night = current.optInt("is_day", -1) == 0,
            warning = warning,
        )
    }

    fun todayText(now: Instant, remaining: Boolean): String? {
        val local = localTime(now)
        val date = local.toLocalDate().toString()
        val index = todayIndex(date) ?: return null
        val highValue = daily.number("temperature_2m_max", index)
        val lowValue = daily.number("temperature_2m_min", index)
        val code = dailyWeatherCode(index)
        val high = degrees(highValue)
        val low = degrees(lowValue)
        val maximum = if (remaining) remainingProbability(local, date)
            else daily.number("precipitation_probability_max", index)
        if (!highValue.isFinite() && !lowValue.isFinite() && !maximum.isFinite() && code < 0) return null
        val probability = if (maximum.isFinite()) "${maximum.roundToInt()}%" else "—"
        return if (remaining) "最高$high 最低$low  降水$probability"
            else "${weatherName(code)}　最高$high／最低$low　降水確率$probability"
    }

    private fun todayIndex(date: String): Int? {
        val days = daily.optJSONArray("time") ?: return null
        return (0 until days.length()).firstOrNull { days.optString(it) == date }
    }

    private fun remainingProbability(local: LocalDateTime, date: String): Double {
        return hourly.timed { hourly.number("precipitation_probability", it) }.asSequence()
            .filter { (end, _) -> end > local && periodStart(end, 60).toLocalDate().toString() == date }
            .map { it.value }.filter { it in 0.0..100.0 }.maxOrNull() ?: Double.NaN
    }

    private fun degrees(value: Double): String = if (value.isFinite()) "${value.roundToInt()}°" else "—"

    // 前回値は同じタイムゾーン・同じ時刻の欠測だけに使う。
    fun fillMissingFrom(previous: NativeForecast): NativeForecast {
        if (zone != previous.zone) return this
        val merged = JSONObject(data.toString())
        val current = merged.getJSONObject("current")
        if (widgetTime() != null && widgetTime() == previous.widgetTime()) {
            for (field in current.keys()) {
                if (current.isNull(field)) previous.current.opt(field)?.let { current.put(field, it) }
            }
        }
        for (section in listOf("hourly", "daily", "minutely_15")) {
            val fresh = merged.optJSONObject(section) ?: continue
            val old = previous.data.optJSONObject(section) ?: continue
            val times = fresh.optJSONArray("time") ?: continue
            val oldTimes = old.optJSONArray("time") ?: continue
            val indexes = (0 until oldTimes.length()).associateBy { oldTimes.optString(it) }
            for (field in fresh.keys()) {
                if (field == "time") continue
                val values = fresh.optJSONArray(field) ?: continue
                val oldValues = old.optJSONArray(field) ?: continue
                for (index in 0 until times.length()) {
                    if (!values.isNull(index)) continue
                    val oldIndex = indexes[times.optString(index)] ?: continue
                    oldValues.opt(oldIndex)?.let { values.put(index, it) }
                }
            }
        }
        return NativeForecast(merged)
    }

    companion object {
        fun downloaded(data: JSONObject): NativeForecast {
            require(!data.optBoolean("error"))
            val forecast = NativeForecast(data)
            require(forecast.widgetTime() != null)
            for ((section, fields) in mapOf(
                "hourly" to listOf("rain", "showers", "snowfall", "temperature_2m", "weather_code", "is_day", "precipitation_probability"),
                "daily" to (listOf("rain_sum", "showers_sum", "weather_code", "temperature_2m_max", "temperature_2m_min", "precipitation_probability_max") +
                    listOf("snowfall_sum").filter { forecast.daily.has(it) }),
                "minutely_15" to listOf("rain", "showers", "snowfall"),
            )) {
                val values = data.getJSONObject(section)
                val times = values.getJSONArray("time")
                require(times.length() > 0)
                for (index in 0 until times.length()) {
                    if (section == "daily") LocalDate.parse(times.getString(index))
                    else LocalDateTime.parse(times.getString(index))
                }
                for (field in fields) {
                    val series = values.getJSONArray(field)
                    require(series.length() == times.length())
                    require((0 until series.length()).all { series.isNull(it) || series.opt(it) is Number })
                }
            }
            require(listOf("temperature_2m", "weather_code", "is_day", "rain", "showers", "snowfall", "wind_speed_10m").all {
                forecast.current.has(it) && (forecast.current.isNull(it) || forecast.current.opt(it) is Number)
            })
            require(forecast.current.optDouble("temperature_2m").isFinite() ||
                forecast.current.optInt("weather_code", -1) >= 0 ||
                forecast.hourly.getJSONArray("temperature_2m").let { values ->
                    (0 until values.length()).any { values.optDouble(it).isFinite() }
                })
            return forecast
        }
    }
}

private val rainWeatherCodes = setOf(51, 53, 55, 56, 57, 61, 63, 65, 66, 67, 80, 81, 82, 95, 96, 99)

// Web の precipitationWeatherCode と同様、雨もにわか雨もなく降雪があるときだけ補正する。
internal fun precipitationWeatherCode(code: Int, rain: Double, showers: Double, snow: Double): Int =
    if (code in rainWeatherCodes && rainAmount(rain, showers) == 0.0 && snow.isFinite() && snow > 0) 73 else code

internal fun weatherName(code: Int, night: Boolean = false): String = when (code) {
    0 -> if (night) "🌙 快晴" else "☀️ 快晴"
    1 -> if (night) "🌙 晴れ" else "🌤️ 晴れ"
    2 -> if (night) "☁️ 晴れ時々くもり" else "⛅ 晴れ時々くもり"
    3 -> "☁️ くもり"
    45 -> "🌫️ 霧"
    48 -> "🌫️ 霧（着氷）"
    51 -> "🌦️ 弱い霧雨"
    53 -> "🌦️ 霧雨"
    55 -> "🌧️ 強い霧雨"
    56, 57 -> "🌧️ 着氷性の霧雨"
    61 -> "🌧️ 小雨"
    63 -> "🌧️ 雨"
    65 -> "🌧️ 強い雨"
    66, 67 -> "🌧️ 着氷性の雨"
    71 -> "🌨️ 小雪"
    73 -> "🌨️ 雪"
    75 -> "❄️ 大雪"
    77 -> "🌨️ 霧雪"
    80, 81 -> "🌦️ にわか雨"
    82 -> "⛈️ 激しいにわか雨"
    85 -> "🌨️ にわか雪"
    86 -> "❄️ 強いにわか雪"
    95 -> "⛈️ 雷雨"
    96 -> "⛈️ ひょうを伴う雷雨"
    99 -> "⛈️ 強いひょうを伴う雷雨"
    else -> "天気不明"
}

internal data class JmaWarning(val code: String, val name: String, val family: String, val level: Int)

private val warningKinds = buildMap {
    fun series(family: String, vararg levels: Triple<String, Int, String>) {
        for ((code, level, name) in levels) put(code, JmaWarning(code, name, family, level))
    }
    for ((name, codes) in listOf(
        "大雨" to listOf("10", "03", "43", "33"),
        "土砂災害" to listOf("29", "09", "49", "39"),
        "高潮" to listOf("19", "08", "48", "38"),
    )) {
        val labels = listOf("注意報", "警報", "危険警報", "特別警報")
        codes.forEachIndexed { index, code ->
            val level = index + 2
            put(code, JmaWarning(code, "レベル$level $name${labels[index]}", name, level))
        }
    }
    series("風", Triple("15", 2, "強風注意報"), Triple("05", 3, "暴風警報"), Triple("35", 5, "暴風特別警報"))
    series("風雪", Triple("13", 2, "風雪注意報"), Triple("02", 3, "暴風雪警報"), Triple("32", 5, "暴風雪特別警報"))
    series("大雪", Triple("12", 2, "大雪注意報"), Triple("06", 3, "大雪警報"), Triple("36", 5, "大雪特別警報"))
    series("波浪", Triple("16", 2, "波浪注意報"), Triple("07", 3, "波浪警報"), Triple("37", 5, "波浪特別警報"))
    for ((code, name) in mapOf("14" to "雷", "17" to "融雪", "20" to "濃霧", "21" to "乾燥",
        "22" to "なだれ", "23" to "低温", "24" to "霜", "25" to "着氷", "26" to "着雪")) {
        series(name, Triple(code, 2, "${name}注意報"))
    }
}

private fun JSONArray.objects() = (0 until length()).mapNotNull { optJSONObject(it) }

internal fun parseJmaWarnings(data: Any, areaCode: String): List<JmaWarning> {
    val reports = when (data) {
        is JSONArray -> data.objects()
        is JSONObject -> listOf(data)
        else -> throw IOException("警報データなし")
    }.filter { it.optJSONObject("warning")?.optJSONArray("class20Items") != null }
        .sortedByDescending { runCatching { Instant.parse(it.optString("reportDatetime")) }.getOrDefault(Instant.EPOCH) }
    if (reports.isEmpty() && !(data is JSONArray && data.length() == 0)) throw IOException("警報データなし")

    val products = mutableSetOf<String>()
    val seen = mutableSetOf<String>()
    val active = mutableListOf<JmaWarning>()
    for (report in reports) {
        val product = report.optString("dataTypeCode")
        if (product.isNotEmpty() && !products.add(product)) continue
        val area = report.getJSONObject("warning").getJSONArray("class20Items").objects()
            .firstOrNull { it.optString("areaCode") == areaCode } ?: continue
        for (kind in area.optJSONArray("kinds")?.objects().orEmpty()) {
            val code = kind.optString("code")
            val status = kind.optString("status")
            if (code.isEmpty() || !seen.add(code) || status.isEmpty() || status == "解除" || status == "発表警報・注意報はなし") continue
            active += warningKinds[code] ?: JmaWarning(code, "警報・注意報（コード$code）", code, 2)
        }
    }
    return active
}
