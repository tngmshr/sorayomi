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
            "&timezone=auto&forecast_days=4&past_hours=24&forecast_hours=26&wind_speed_unit=ms" +
            "&current=temperature_2m,weather_code,is_day,precipitation,wind_speed_10m" +
            "&hourly=temperature_2m,weather_code,is_day,precipitation,precipitation_probability" +
            "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max" +
            "&minutely_15=precipitation&past_minutely_15=4&forecast_minutely_15=14")
        return NativeForecast(JSONObject(data))
    }

    fun warnings(office: String, code: String): List<JmaWarning> =
        parseJmaWarnings(JSONTokener(get("https://www.jma.go.jp/bosai/warning/data/r8/$office.json")).nextValue(), code)
}

internal val weatherClock: DateTimeFormatter = DateTimeFormatter.ofPattern("H時mm分", Locale.JAPAN)
private val widgetClock = DateTimeFormatter.ofPattern("HH時mm分", Locale.JAPAN)

internal data class WidgetDay(val date: LocalDate, val code: Int, val high: Double, val low: Double, val rain: Double)
internal data class SmallWeather(val temperature: String, val probability: String, val code: Int, val daylight: Boolean)

internal class NativeForecast(val data: JSONObject) {
    private val zone = ZoneId.of(data.getString("timezone"))
    private val current = data.getJSONObject("current")
    private val hourly = data.getJSONObject("hourly")
    private val daily = data.getJSONObject("daily")

    fun localTime(instant: Instant): LocalDateTime = LocalDateTime.ofInstant(instant, zone)

    fun widgetTime(): LocalDateTime? = parseTime(current.optString("time"))

    fun widgetCurrent(): String? {
        val time = widgetTime() ?: return null
        val temperature = current.optDouble("temperature_2m").takeIf(Double::isFinite) ?: return null
        return "${time.format(widgetClock)}現在：${String.format(Locale.JAPAN, "%.1f", temperature)}℃"
    }

    fun widgetDays(now: Instant): List<WidgetDay> {
        val start = localTime(now).toLocalDate()
        return (0L..3L).map { start.plusDays(it) }.map { date ->
            val index = todayIndex(date.toString()) ?: -1
            WidgetDay(date, daily.optJSONArray("weather_code")?.optInt(index, -1) ?: -1,
                daily.number("temperature_2m_max", index), daily.number("temperature_2m_min", index),
                daily.number("precipitation_probability_max", index))
        }
    }

    fun widgetTemperatures(anchor: LocalDateTime): TemperatureSeries = temperatureSeries(hourly.timed { index ->
        WidgetHour(hourly.number("temperature_2m", index).takeIf(Double::isFinite),
            hourly.optJSONArray("weather_code")?.optInt(index, -1) ?: -1,
            hourly.optJSONArray("is_day")?.optInt(index, 1) != 0)
    }, anchor)

    fun widgetRain(anchor: LocalDateTime): List<Double?> {
        val minutes = data.optJSONObject("minutely_15")
        return rainBand(anchor, minutes?.timed { minutes.number("precipitation", it) }.orEmpty(),
            hourly.timed { hourly.number("precipitation", it) })
    }

    fun rainTimeline(now: Instant): RainTimeline {
        val minutes = data.optJSONObject("minutely_15")
        val local = localTime(now)
        val anchor = widgetTime()
        val wetNow = anchor != null && local >= anchor && local < anchor.plusMinutes(30) && current.optDouble("precipitation") >= 0.1
        return rainTimeline(local, minutes?.timed { minutes.number("precipitation", it) }.orEmpty(),
            hourly.timed { hourly.number("precipitation", it) }, wetNow)
    }

    fun smallWeather(now: Instant): SmallWeather {
        val local = localTime(now)
        val probability = remainingProbability(local, local.toLocalDate().toString())
        return SmallWeather(degrees(current.optDouble("temperature_2m")),
            if (probability.isFinite()) "${probability.roundToInt()}%" else "—",
            current.optInt("weather_code", -1), current.optInt("is_day", 1) != 0)
    }

    fun tomorrowUmbrella(now: Instant): String? {
        val index = todayIndex(localTime(now).toLocalDate().plusDays(1).toString()) ?: return null
        val code = daily.optJSONArray("weather_code")?.optInt(index, -1) ?: -1
        val probability = daily.number("precipitation_probability_max", index)
        if (code !in 51..67 && code !in 80..82 && code !in 95..99) return null
        return if (probability >= 70) "明日の降水確率は最大${probability.roundToInt()}%です。" else null
    }

    fun widgetWeatherKnown(): Boolean = current.optInt("weather_code", -1) >= 0

    private fun JSONObject.number(key: String, index: Int) = optJSONArray(key)?.optDouble(index) ?: Double.NaN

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
        val weather = weatherName(current.optInt("weather_code", -1), current.optInt("is_day") == 0)
        return "${degrees(current.optDouble("temperature_2m"))}  $weather"
    }

    fun cat(now: Instant, warning: Boolean): WeatherCat {
        val index = todayIndex(localTime(now).toLocalDate().toString()) ?: -1
        return catMood(
            code = current.optInt("weather_code", -1),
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
        val high = degrees(daily.getJSONArray("temperature_2m_max").optDouble(index))
        val low = degrees(daily.getJSONArray("temperature_2m_min").optDouble(index))
        val maximum = if (remaining) remainingProbability(local, date)
            else daily.getJSONArray("precipitation_probability_max").optDouble(index)
        val probability = if (maximum.isFinite()) "${maximum.roundToInt()}%" else "—"
        return if (remaining) "最高$high 最低$low  降水$probability"
            else "${weatherName(daily.getJSONArray("weather_code").optInt(index, -1))}　最高$high／最低$low　降水確率$probability"
    }

    private fun todayIndex(date: String): Int? {
        val days = daily.optJSONArray("time") ?: return null
        return (0 until days.length()).firstOrNull { days.optString(it) == date }
    }

    private fun remainingProbability(local: LocalDateTime, date: String): Double {
        val times = hourly.optJSONArray("time") ?: return Double.NaN
        val values = hourly.optJSONArray("precipitation_probability") ?: return Double.NaN
        val hour = local.toString().substring(0, 13)
        return (0 until times.length()).asSequence()
            .filter { times.optString(it).let { time -> time.startsWith(date) && time.take(13) >= hour } }
            .map { values.optDouble(it) }.filter { it.isFinite() }.maxOrNull() ?: Double.NaN
    }

    fun rainStart(now: Instant): LocalDateTime? {
        val currentMm = current.optDouble("precipitation")
        if (!currentMm.isFinite() || currentMm >= 0.1) return null
        val local = localTime(now)
        val series = data.optJSONObject("minutely_15") ?: return null
        val times = series.getJSONArray("time")
        val values = series.getJSONArray("precipitation")
        for (i in 0 until times.length()) {
            val end = LocalDateTime.parse(times.getString(i))
            // 予報時刻は直前15分の降水量を示す。
            val start = end.minusMinutes(15)
            if (end <= local) continue
            if (start > local.plusHours(1)) break
            if (values.optDouble(i) >= 0.1) return maxOf(start, local)
        }
        return null
    }

    private fun degrees(value: Double): String = if (value.isFinite()) "${value.roundToInt()}°" else "—"
}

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
