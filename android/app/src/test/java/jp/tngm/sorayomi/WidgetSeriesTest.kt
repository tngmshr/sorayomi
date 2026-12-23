package jp.tngm.sorayomi

import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.util.TimeZone

// Android の描画環境や追加依存を使わず、work/check-android.ps1 から JVM 上で検証する。
object WidgetSeriesTest {
    @JvmStatic
    fun main(args: Array<String>) {
        temperaturesUseTheSameClockForBothDays()
        temperaturesKeepMissingHoursAndIgnoreNonFiniteValues()
        rainUsesQuarterHoursThenThePrecedingHourlySum()
        timelineKeepsQuarterHourAndHourlyCoverageAcrossMidnight()
        forecastParserHandlesNewAndCachedResponses()
        separatesRainShowersAndSnow()
        correctsSnowOnlyWeatherInWidgetsAndCat()
        usesBeginningOfAccumulationForNotificationsAndProbability()
        validatesDownloadsAndPreservesMatchingCachedValues()
        checksNotificationWindowsAndFreshness()
        selectsMiniRadarForecastsLikeWeb()
        formatsTemperatureTicksRainAndCurrentLabel()
        formatsRainTimelineScaleLabelsAndSummary()
        formatsMiniRadarLabelsAndBlendedLegend()
        computesFourDayPopSameAsWeb()
        usesHourlyForecastWhenCurrentIsStale()
        checksForecastAgeAndBitmapScaling()
        println("Kotlin: 気温、雨・雪、猫の表情、積算区間、日付またぎ、キャッシュ、通知時間帯、レーダー選択、表示補助ロジック、0℃軸・鮮度判定の全17項目に合格")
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
        check(forecast.widgetCurrent() == "予報 14.6℃（13:05）")
        check(forecast.widgetDays(now).let { it.size == 4 && it[1].rain.isNaN() && it[3].date.toString() == "2026-12-01" })
        check(forecast.widgetTemperatures(anchor).let { it.past[0]?.temperature == 12.1 && it.future[1]?.temperature == null })
        check(forecast.widgetRain(anchor).all { it == null })
        data.getJSONObject("current").remove("time")
        data.getJSONObject("hourly").remove("temperature_2m")
        data.remove("minutely_15")
        val old = NativeForecast(data)
        check(old.widgetCurrent() == null && old.widgetTemperatures(anchor).highest == null)
        check(old.widgetRain(anchor).all { it == null })
        check(old.smallWeather(now).probability == "—")
        check(old.tomorrowUmbrella(now) == null)
        check(old.tomorrowUmbrella(now.plusSeconds(86400)) == null)
    }

    private fun timelineKeepsQuarterHourAndHourlyCoverageAcrossMidnight() {
        val now = LocalDateTime.parse("2026-12-01T23:37")
        val midnight = now.toLocalDate().plusDays(1).atStartOfDay()
        val quarterHour = mapOf(midnight.minusMinutes(15) to 0.0, midnight to 0.0, midnight.plusMinutes(15) to 0.2)
        val hourly = mapOf(midnight.plusHours(2) to 1.0, midnight.plusHours(3) to 0.0)
        val timeline = rainTimeline(now, quarterHour, hourly, wetNow = false)
        check(timeline.bars.first() == RainBar(0, 8, 0.0, near = true, midnight.minusMinutes(30)))
        check(timeline.bars.last().end == 14 * 60)
        check(timeline.bars.zipWithNext().all { (a, b) -> a.end == b.start })
        check(timeline.bars.first { it.start == 120 } == RainBar(120, 143, 1.0, near = false, midnight.plusHours(1)))
        check(timeline.summary() == "この先2時間に雨の可能性")
        check(rainTimeline(now, emptyMap(), hourly, wetNow = false).summary() == "明日1時台に雨の可能性")
        check(rainTimeline(now, emptyMap(), emptyMap(), wetNow = false).summary() == "雨量データなし")
    }

    private val sampleTime = Instant.parse("2026-12-01T14:30:00Z")

    private fun response() = JSONObject("""
        {"timezone":"Asia/Tokyo",
         "current":{"time":"2026-12-01T23:30","temperature_2m":3,"weather_code":73,"is_day":0,
            "wind_speed_10m":2,"rain":0,"showers":0,"snowfall":0},
         "hourly":{"time":["2026-12-01T23:00","2026-12-02T00:00","2026-12-02T01:00"],
            "temperature_2m":[3,2,1],"weather_code":[73,73,73],"is_day":[0,0,0],
            "rain":[0,0,0],"showers":[0,0,0],"snowfall":[0,1,3],"precipitation_probability":[99,60,80]},
         "minutely_15":{"time":["2026-12-01T23:45","2026-12-02T00:00","2026-12-02T00:15"],
            "rain":[0,0,0],"showers":[0,0,0],"snowfall":[0,0,1]},
         "daily":{"time":["2026-12-01","2026-12-02"],"weather_code":[73,73],"temperature_2m_max":[5,4],
            "temperature_2m_min":[0,-1],"precipitation_probability_max":[99,85],"rain_sum":[0,0],"showers_sum":[0,0]}}
    """.trimIndent())

    private fun separatesRainShowersAndSnow() {
        val payload = response()
        val snow = NativeForecast.downloaded(payload)
        check(snow.rainTimeline(sampleTime).summary() == "この先2時間に雪の可能性")
        check(snow.rainTimeline(sampleTime).rainNotice() == null)
        check(snow.tomorrowUmbrella(sampleTime) == null)
        check(snow.widgetRain(snow.localTime(sampleTime)).filterNotNull().all { it == 0.0 })
        payload.getJSONObject("minutely_15").getJSONArray("showers").put(2, 0.2)
        payload.getJSONObject("daily").getJSONArray("showers_sum").put(1, 0.2)
        val mixed = NativeForecast.downloaded(payload)
        check(mixed.rainTimeline(sampleTime).summary(3) == "この先3時間に雨・雪の可能性")
        check(mixed.rainTimeline(sampleTime).rainNotice() == "この先1時間に雨の可能性")
        check(mixed.tomorrowUmbrella(sampleTime) == "明日は雨の予報です。降水確率は最大85%。")
        payload.getJSONObject("current").put("rain", 0.1)
        check(NativeForecast.downloaded(payload).rainTimeline(sampleTime).rainNotice() == null)
        check(rainAmount(0.25, 0.5) == 0.75 && rainAmount(0.0, null) == null)
    }

    private fun correctsSnowOnlyWeatherInWidgetsAndCat() {
        val payload = response()
        val current = payload.getJSONObject("current").put("weather_code", 61).put("snowfall", 1)
        val daily = payload.getJSONObject("daily").put("weather_code", JSONArray("[61,63]")).put("snowfall_sum", JSONArray("[2,0]"))
        payload.getJSONObject("hourly").put("weather_code", JSONArray("[61,61,61]"))
        val forecast = NativeForecast.downloaded(payload)
        check(forecast.smallWeather(sampleTime).code == 73 && forecast.cat(sampleTime, false) == WeatherCat.SNOW)
        check(forecast.currentText().contains("雪"))
        check(forecast.widgetTemperatures(forecast.localTime(sampleTime)).future[1]?.code == 73)
        check(forecast.widgetDays(sampleTime).take(2).map { it.code } == listOf(73, 63))
        current.put("showers", 0.2)
        check(NativeForecast.downloaded(payload).smallWeather(sampleTime).code == 61)
        current.put("showers", JSONObject.NULL)
        daily.remove("snowfall_sum")
        check(NativeForecast.downloaded(payload).let { it.smallWeather(sampleTime).code == 61 && it.widgetDays(sampleTime).first().code == 61 })
    }

    private fun usesBeginningOfAccumulationForNotificationsAndProbability() {
        val data = response()
        val hourly = data.getJSONObject("hourly")
        hourly.getJSONArray("showers").put(2, 0.3)
        val minutes = data.getJSONObject("minutely_15")
        minutes.getJSONArray("showers").put(2, JSONObject.NULL)
        val forecast = NativeForecast.downloaded(data)
        val timeline = forecast.rainTimeline(sampleTime)
        check(timeline.rainNotice() == "明日0時台に雨の可能性")
        val wet = timeline.bars.first { it.wet }
        check(wet.intervalStart == LocalDateTime.parse("2026-12-02T00:00"))
        check(forecast.smallWeather(sampleTime).probability == "60%")
        val later = Instant.parse("2026-12-01T15:00:00Z")
        check(forecast.smallWeather(later).probability == "80%")
        val afterEnd = forecast.rainTimeline(Instant.parse("2026-12-01T16:00:00Z"))
        check(afterEnd.bars.none { it.wet })
    }

    private fun validatesDownloadsAndPreservesMatchingCachedValues() {
        val previous = NativeForecast.downloaded(response())
        val data = response()
        val current = data.getJSONObject("current")
        current.put("temperature_2m", JSONObject.NULL)
        val hours = data.getJSONObject("hourly")
        hours.getJSONArray("time").put(0, "2026-12-01T22:00")
        hours.getJSONArray("temperature_2m").put(0, JSONObject.NULL).put(1, JSONObject.NULL)
        val forecast = NativeForecast.downloaded(data)
        val kept = forecast.fillMissingFrom(previous)
        check(kept.smallWeather(sampleTime).temperature == "3°")
        val temperatures = kept.data.getJSONObject("hourly").getJSONArray("temperature_2m")
        check(temperatures.isNull(0) && temperatures.getInt(1) == 2)
        current.put("time", "2026-12-01T23:45")
        check(NativeForecast.downloaded(data).fillMissingFrom(previous).smallWeather(sampleTime).temperature == "—")
        check(runCatching { NativeForecast.downloaded(JSONObject("""{"error":true}""")) }.isFailure)
        hours.getJSONArray("time").put(2, "不正な時刻")
        check(runCatching { NativeForecast.downloaded(data) }.isFailure)
        hours.getJSONArray("time").put(2, "2026-12-02T01:00")
        hours.put("rain", JSONArray("[0]"))
        check(runCatching { NativeForecast.downloaded(data) }.isFailure)
    }

    private fun checksNotificationWindowsAndFreshness() {
        val original = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone("America/Los_Angeles"))
            fun time(iso: String) = Instant.parse("2026-12-01T${iso}:00Z")
            check(notificationDate(time("08:59")) == null)
            check(notificationDate(time("09:00")) == "2026-12-01")
            check(notificationDate(time("12:00")) == null)
            check(notificationDate(time("22:00"), LocalTime.of(7, 0)) == "2026-12-02")
            check(notificationDate(time("15:30"), LocalTime.of(23, 30)) == "2026-12-01")
            check(notificationDate(time("17:30"), LocalTime.of(23, 30)) == null)
        } finally {
            TimeZone.setDefault(original)
        }
        val sent = 10_000L
        val next = sent + 3 * 60 * 60 * 1000
        val recorded = mapOf(rainSentKey("地点A") to sent)
        check(!rainCooldownPassed(next - 1, recorded.getValue(rainSentKey("地点A"))))
        check(rainCooldownPassed(next - 1, recorded[rainSentKey("地点B")] ?: 0))
        check(rainCooldownPassed(next, sent))
        check(!isWidgetStale(sent + 7_200_000L, sent) && isWidgetStale(sent + 7_200_001L, sent))
        check(!isWidgetStale(sent, 0) && isWidgetStale(sent - 1, sent))
        val recent = sent + 1_799_999L
        check(!shouldRefreshRadar(recent, sent, force = false, failed = false, hasCache = true))
        check(shouldRefreshRadar(recent, sent, force = true, failed = false, hasCache = true))
        check(shouldRefreshRadar(recent, sent, force = false, failed = true, hasCache = true))
        check(shouldRefreshRadar(recent, sent, force = false, failed = false, hasCache = false))
        check(shouldRefreshRadar(recent + 1, sent, force = false, failed = false, hasCache = true))
    }

    private fun selectsMiniRadarForecastsLikeWeb() {
        val sample = JSONObject(File("dev-samples/rasrf-target-times.json").readText())
        val entries = sample.getJSONArray("targetTimes")
        val frames = radarFrames(entries, "rasrf")
        val observed = Instant.parse("2026-12-04T21:00:00Z")
        val cutoff = observed.plusSeconds(3600)
        val forecast = selectForecastFrames(frames, cutoff)
        check(forecast.size == 13)
        check(forecast.first().validTime == cutoff.plusSeconds(3600))
        check(forecast.zipWithNext().all { (a, b) -> b.validTime.epochSecond - a.validTime.epochSecond == 3600L })
        check(forecast.take(5).all { it.member == "immed" && it.baseTime == observed })
        check(forecast.drop(5).all { it.member == "none" && it.base == "20261204200000" })
        check(miniRadarForecast(frames, observed, cutoff) == forecast.take(2))
        check(forecast.take(2).map { it.valid } == listOf("20261204230000", "20261205000000"))
        check(miniRadarForecast(forecast.take(1), observed, cutoff).isEmpty())

        val delayedPanels = miniRadarForecast(frames, observed.minusSeconds(300), cutoff.minusSeconds(300))
        check(delayedPanels.map { it.valid } == listOf("20261204220000", "20261205000000"))
        check(delayedPanels.all { it.member == "immed" && it.baseTime == observed })
        val laterObservation = observed.plusSeconds(300)
        val laterPanels = miniRadarForecast(frames, laterObservation, cutoff)
        check(laterPanels.map { it.valid } == listOf("20261204230000", "20261205010000"))

        val partial = forecast[1].copy(base = "20261204211000", valid = "20261205001000",
            baseTime = observed.plusSeconds(600), validTime = forecast[1].validTime.plusSeconds(600))
        val withPartial = selectForecastFrames(frames + partial, cutoff)
        check(withPartial.take(4) == listOf(forecast[0], forecast[1], partial, forecast[2]))
        check(withPartial.zipWithNext().all { (a, b) -> b.validTime.epochSecond - a.validTime.epochSecond in 1L..3600L })
        check(useMiniRadar(220f, 105f) && !useMiniRadar(219f, 130f) && !useMiniRadar(300f, 70f))
    }

    private fun formatsTemperatureTicksRainAndCurrentLabel() {
        // すべて正
        check(temperatureAxisTicks(3.0, 12.0) == listOf(15.0, 10.0, 5.0, 0.0))
        check(temperatureAxisTicks(25.0, 34.0) == listOf(35.0, 30.0, 25.0))
        check(temperatureAxisTicks(26.0, 29.0) == listOf(30.0, 28.0, 26.0))
        // すべて負
        check(temperatureAxisTicks(-34.0, -25.0) == listOf(-25.0, -30.0, -35.0))
        check(temperatureAxisTicks(-12.0, -2.0) == listOf(0.0, -5.0, -10.0, -15.0))
        check(temperatureAxisTicks(-14.0, -6.0) == listOf(-5.0, -10.0, -15.0))
        check(temperatureAxisTicks(5.1, 14.3) == listOf(15.0, 10.0, 5.0))
        // 0 を跨ぐ
        check(temperatureAxisTicks(-3.0, 6.0) == listOf(10.0, 5.0, 0.0, -5.0))
        check(temperatureAxisTicks(-1.5, 4.5) == listOf(6.0, 4.0, 2.0, 0.0, -2.0))
        // 幅が狭い
        check(temperatureAxisTicks(18.0, 19.0) == listOf(20.0, 18.0, 16.0))
        check(temperatureAxisTicks(0.0, 0.0) == listOf(4.0, 2.0, 0.0))
        // 幅が広い（30℃以上）
        check(temperatureAxisTicks(-5.0, 30.0) == listOf(40.0, 20.0, 0.0, -20.0))
        check(temperatureAxisTicks(0.0, 32.0) == listOf(40.0, 20.0, 0.0))
        check(formatHourRain(null) == null && formatHourRain(0.49) == null)
        check(formatHourRain(0.5) == "1mm" && formatHourRain(2.6) == "3mm")
        check(formatHourProbability(null) == null && formatHourProbability(-1) == null && formatHourProbability(101) == null)
        check(formatHourProbability(0) == "0%" && formatHourProbability(80) == "80%")
        val data = response()
        val hourly = data.getJSONObject("hourly")
        hourly.getJSONArray("rain").put(1, 0.8)
        hourly.getJSONArray("showers").put(1, 0.7)
        val forecast = NativeForecast(data)
        val series = forecast.widgetTemperatures(LocalDateTime.parse("2026-12-01T23:30"))
        check(series.future[1]?.rain == 1.5)
        check(series.future[0]?.precipitationProbability == 99)
        check(series.future[1]?.precipitationProbability == 60)
        check(series.now == LocalDateTime.parse("2026-12-01T23:30"))
    }

    private fun formatsRainTimelineScaleLabelsAndSummary() {
        val dryScale = rainTimelineScale(0.0)
        check(dryScale == RainTimelineScale(2.0, listOf(1.0, 2.0)))
        val midScale = rainTimelineScale(1.5)
        check(midScale == RainTimelineScale(2.0, listOf(1.0, 2.0)))
        check(rainTimelineScale(2.5) == RainTimelineScale(4.0, listOf(2.0, 4.0)))
        check(formatRainRate(1.5) == "1.5mm/h" && formatRainRate(12.3) == "12mm/h")
        check(formatScaleTick(1.0) == "1" && formatScaleTick(0.5) == "0.5")

        val now = LocalDateTime.parse("2026-12-01T22:15")
        check(rainTimelineAxisLabels(now, includeMid = true) == listOf(0 to "22時", 120 to "0時", 480 to "6時", 840 to "12時"))
        check(rainTimelineAxisLabels(now, includeMid = false) == listOf(0 to "22時", 120 to "0時", 840 to "12時"))

        val upcoming = rainTimeline(
            now,
            mapOf(now.plusMinutes(45).withMinute(0).plusMinutes(60) to 0.375),
            emptyMap(),
            wetNow = false,
        )
        check(upcoming.timelineSummary() == "23時ごろから雨（最大 1.5mm/h）")
        val dry = rainTimeline(
            now,
            emptyMap(),
            (0L..15L).associate { now.truncatedTo(java.time.temporal.ChronoUnit.HOURS).plusHours(it) to 0.0 },
            wetNow = false,
        )
        check(dry.timelineSummary() == "この先14時間 雨の予報なし")
        val faint = RainTimeline(now, listOf(RainBar(0, 15, 0.2, true, now), RainBar(15, 840, null, false, now)), wetNow = false)
        check(faint.timelineSummary() == "この先14時間 ごく弱い雨（最大 0.2mm/h）")
    }

    private fun formatsMiniRadarLabelsAndBlendedLegend() {
        val current = RadarFrame("20261208131500", "20261208131500",
            Instant.parse("2026-12-08T13:15:00Z"), Instant.parse("2026-12-08T13:15:00Z"), "none")
        val f1 = RadarFrame("20261208131500", "20261208150000",
            Instant.parse("2026-12-08T13:15:00Z"), Instant.parse("2026-12-08T15:00:00Z"), "immed")
        val f3 = RadarFrame("20261208131500", "20261208170000",
            Instant.parse("2026-12-08T13:15:00Z"), Instant.parse("2026-12-08T17:00:00Z"), "immed")
        check(miniRadarPanelLabels(current, listOf(f1, f3)) == listOf("今 22:15", "1時間後 23時台", "3時間後 1時台"))
        val offHour = f1.copy(validTime = f1.validTime.plusSeconds(50 * 60))
        check(miniRadarPanelLabels(current, listOf(offHour, f3))[1] == "1時間後 23:50〜")
        val blended = blendRadarLegendColor(0xFF218CFF.toInt(), alpha = 172, base = 0xFFF5F5F5.toInt())
        check((blended ushr 24) == 0xFF)
        check(((blended ushr 16) and 0xFF) in 90..115)
        check((blended and 0xFF) == 252)
    }

    private fun computesFourDayPopSameAsWeb() {
        val day = "2026-12-11"
        val dayStart = LocalDateTime.parse("${day}T00:00")
        val times = (0L..25L).map { dayStart.plusHours(it).toString() }
        val probs = (0..25).map { idx ->
            when (idx) {
                0 -> 80 // 前日23時台（Open-Meteo daily.precipitation_probability_max に含まれ得る）
                14 -> 77 // 当日13時台
                25 -> 95 // 翌日0時台
                else -> 20
            }
        }
        val hourly = JSONObject()
            .put("time", JSONArray(times))
            .put("temperature_2m", JSONArray(List(times.size) { 10.0 }))
            .put("weather_code", JSONArray(List(times.size) { 1 }))
            .put("is_day", JSONArray(List(times.size) { 1 }))
            .put("rain", JSONArray(List(times.size) { 0.0 }))
            .put("showers", JSONArray(List(times.size) { 0.0 }))
            .put("snowfall", JSONArray(List(times.size) { 0.0 }))
            .put("precipitation_probability", JSONArray(probs))
        val daily = JSONObject()
            .put("time", JSONArray(listOf(day, "2026-12-12")))
            .put("weather_code", JSONArray(listOf(3, 1)))
            .put("temperature_2m_max", JSONArray(listOf(15.0, 16.0)))
            .put("temperature_2m_min", JSONArray(listOf(5.0, 6.0)))
            .put("precipitation_probability_max", JSONArray(listOf(80, 95)))
        val root = JSONObject()
            .put("timezone", "Asia/Tokyo")
            .put("current", JSONObject().put("time", "${day}T09:00").put("temperature_2m", 11.0).put("weather_code", 3))
            .put("hourly", hourly)
            .put("daily", daily)
        val forecast = NativeForecast(root)
        val days = forecast.widgetDays(Instant.parse("2026-12-11T00:00:00Z"))
        check(days[0].rain == 77.0)
        check(days[1].rain == 95.0) // 24時間揃わない日は daily 値を使う
    }

    private fun usesHourlyForecastWhenCurrentIsStale() {
        val forecast = NativeForecast.downloaded(response())
        val beforeCutoff = Instant.parse("2026-12-01T15:14:00Z") // JST 00:14（current 23:30 から 44分後）
        check(forecast.smallWeather(beforeCutoff).temperature == "3°")
        check(forecast.widgetCurrent(beforeCutoff) == "予報 3.0℃（23:30）")

        val atCutoff = Instant.parse("2026-12-01T15:15:00Z") // JST 00:15（45分後）
        check(forecast.smallWeather(atCutoff).temperature == "2°")
        check(forecast.widgetCurrent(atCutoff) == "予報 2.0℃（00:00）")

        val nextHour = Instant.parse("2026-12-01T16:00:00Z") // JST 01:00
        check(forecast.smallWeather(nextHour).temperature == "1°")
        check(forecast.widgetCurrent(nextHour) == "予報 1.0℃（01:00）")

        val outOfRange = Instant.parse("2026-12-01T18:00:00Z") // JST 03:00（hourly 外）
        check(forecast.smallWeather(outOfRange).temperature == "3°")
        check(forecast.widgetCurrent(outOfRange) == "予報 3.0℃（23:30）")
    }

    private fun checksForecastAgeAndBitmapScaling() {
        val now = 2_000_000L
        val fifteenMin = 15 * 60 * 1000L
        check(isForecastOlderThan(now, 0L, fifteenMin))
        check(isForecastOlderThan(now, now + 1, fifteenMin))
        check(isForecastOlderThan(now, now - fifteenMin, fifteenMin))
        check(!isForecastOlderThan(now, now - fifteenMin + 1, fifteenMin))

        check(widgetPerImageMaxPixels(1) == 350_000)
        check(widgetPerImageMaxPixels(2) == 350_000)
        check(widgetPerImageMaxPixels(4) == 175_000)

        val fullScale = widgetBitmapScale(3.0f, 274, 114, 350_000, 1.0f)
        check(fullScale == 3.0f)
        val midScale = widgetBitmapScale(3.0f, 274, 114, 350_000, 0.6f)
        check(midScale > 1.79f && midScale < 1.81f)
        val fourSizeScale = widgetBitmapScale(3.0f, 300, 300, widgetPerImageMaxPixels(4), 1.0f)
        check(300 * fourSizeScale * 300 * fourSizeScale <= 175_001f)
    }
}
