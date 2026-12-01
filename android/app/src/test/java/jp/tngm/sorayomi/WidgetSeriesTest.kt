package jp.tngm.sorayomi

import org.json.JSONObject
import java.time.Instant
import java.time.LocalDateTime

// Android の描画環境や追加依存を使わず、work/check-android.ps1 から JVM 上で検証する。
object WidgetSeriesTest {
    @JvmStatic
    fun main(args: Array<String>) {
        temperaturesUseTheSameClockForBothDays()
        temperaturesKeepMissingHoursAndIgnoreNonFiniteValues()
        rainUsesQuarterHoursThenThePrecedingHourlySum()
        timelineKeepsQuarterHourAndHourlyCoverageAcrossMidnight()
        forecastParserHandlesNewAndCachedResponses()
        println("Kotlin: 気温、降水の帯、雨の時間帯の欠測と日付またぎ、旧予報キャッシュを検証")
    }

    private fun temperaturesUseTheSameClockForBothDays() {
        val now = LocalDateTime.parse("2026-11-28T22:34")
        val start = now.withMinute(0)
        val hours = (-24L..24L).associate { start.plusHours(it) to WidgetHour(it.toDouble(), 2, false) }
        val series = temperatureSeries(hours, now)
        check(series.start == start)
        check(series.future.size == 25 && series.past.size == 25)
        check(series.future[0]?.temperature == 0.0 && series.past[0]?.temperature == -24.0)
        check(series.future[24]?.temperature == 24.0 && series.past[24]?.temperature == 0.0)
        check(series.highest == IndexedValue(24, 24.0) && series.lowest == IndexedValue(0, 0.0))
        check(series.start.plusHours(3).hour == 1 && series.future[3]?.daylight == false)
    }

    private fun temperaturesKeepMissingHoursAndIgnoreNonFiniteValues() {
        val now = LocalDateTime.parse("2026-11-28T12:00")
        val hours = mapOf(now to WidgetHour(4.5, 0, true), now.plusHours(2) to WidgetHour(4.5, 0, true),
            now.plusHours(3) to WidgetHour(Double.NaN, 3, true), now.minusHours(18) to WidgetHour(-10.0, 73, false))
        val series = temperatureSeries(hours, now)
        check(series.future[1] == null && series.past[6]?.temperature == -10.0)
        check(series.highest == IndexedValue(0, 4.5) && series.lowest == series.highest)
        check(temperatureSeries(emptyMap(), now).highest == null)
    }

    private fun rainUsesQuarterHoursThenThePrecedingHourlySum() {
        val now = LocalDateTime.parse("2026-11-28T23:37")
        val anchor = now.withMinute(30)
        val minutes = mapOf(anchor to 0.25, anchor.plusMinutes(15) to 0.0, anchor.plusMinutes(30) to Double.NaN)
        val hourly = mapOf(anchor.withMinute(0) to 1.0, anchor.plusMinutes(30) to 8.0,
            anchor.plusMinutes(90) to 2.0, anchor.plusMinutes(150) to -1.0)
        val band = rainBand(now, minutes, hourly)
        check(band.size == 16)
        check(band.take(7) == listOf(1.0, 1.0, 8.0, 1.0, 0.0, 8.0, 2.0))
        check(band[9] == 2.0 && band[10] == null && band.last() == null)
        check(rainBand(now, emptyMap(), emptyMap()).all { it == null })
    }

    private fun forecastParserHandlesNewAndCachedResponses() {
        val data = JSONObject("""
            {"timezone":"Asia/Tokyo",
             "current":{"time":"2026-11-28T13:05","temperature_2m":14.6,"weather_code":2},
             "hourly":{"time":["2026-11-27T13:00","2026-11-28T13:00","2026-11-28T14:00"],
                "temperature_2m":[12.1,15.0,null],"weather_code":[0,2,3],"is_day":[1,1,1],"precipitation":[0,0,1.2]},
             "minutely_15":{"time":["2026-11-28T13:15"],"precipitation":[0.1]},
             "daily":{"time":["2026-11-28","2026-11-29","2026-11-30","2026-12-01"],
                "weather_code":[2,3,61,0],"temperature_2m_max":[16,14,12,15],
                "temperature_2m_min":[8,7,9,6],"precipitation_probability_max":[10,null,80,5]}}
        """.trimIndent())
        val forecast = NativeForecast(data)
        val now = Instant.parse("2026-11-28T04:06:00Z")
        val anchor = checkNotNull(forecast.widgetTime())
        check(forecast.widgetCurrent() == "13時05分現在：14.6℃")
        check(forecast.widgetDays(now).let { it.size == 4 && it[1].rain.isNaN() && it[3].date.toString() == "2026-12-01" })
        check(forecast.widgetTemperatures(anchor).let { it.past[0]?.temperature == 12.1 && it.future[1]?.temperature == null })
        check(forecast.widgetRain(anchor).subList(3, 6) == listOf(0.0, 0.4, 1.2))
        data.getJSONObject("current").remove("time")
        data.getJSONObject("hourly").remove("temperature_2m")
        data.remove("minutely_15")
        val old = NativeForecast(data)
        check(old.widgetCurrent() == null && old.widgetTemperatures(anchor).highest == null)
        check(old.widgetRain(anchor)[4] == 1.2)
        check(old.smallWeather(now).probability == "—")
        check(old.tomorrowUmbrella(now) == null)
        check(old.tomorrowUmbrella(now.plusSeconds(86400)) == "明日の降水確率は最大80%です。")
    }

    private fun timelineKeepsQuarterHourAndHourlyCoverageAcrossMidnight() {
        val now = LocalDateTime.parse("2026-12-01T23:37")
        val midnight = now.toLocalDate().plusDays(1).atStartOfDay()
        val quarterHour = mapOf(midnight.minusMinutes(15) to 0.0, midnight to 0.0, midnight.plusMinutes(15) to 0.2)
        val hourly = mapOf(midnight.plusHours(2) to 1.0, midnight.plusHours(3) to 0.0)
        val timeline = rainTimeline(now, quarterHour, hourly, wetNow = false)
        check(timeline.bars.first() == RainBar(0, 8, 0.0, near = true))
        check(timeline.bars.last().end == 14 * 60)
        check(timeline.bars.zipWithNext().all { (a, b) -> a.end == b.start })
        check(timeline.bars.first { !it.near } == RainBar(120, 143, 1.0, near = false))
        check(timeline.summary() == "明日0:00ごろ降り始めそう")
        check(rainTimeline(now, emptyMap(), hourly, wetNow = false).summary() == "明日1時台に雨の可能性")
        check(rainTimeline(now, emptyMap(), emptyMap(), wetNow = false).summary() == "降水データなし")
    }
}
