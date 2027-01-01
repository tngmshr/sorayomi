package jp.tngm.sorayomi

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.temporal.ChronoUnit
import java.util.TimeZone

// Android の描画環境や追加依存を使わず、work/check-android.ps1 から JVM 上で検証する。
object WidgetSeriesTest {
    @JvmStatic
    fun main(args: Array<String>) {
        temperaturesUseTheSameClockForBothDays()
        temperaturesKeepMissingHoursAndIgnoreNonFiniteValues()
        timelineKeepsHourlyCoverageAcrossMidnight()
        forecastParserHandlesNewAndCachedResponses()
        separatesRainShowersAndSnow()
        correctsSnowOnlyWeatherInWidgetsAndCat()
        usesBeginningOfAccumulationForProbability()
        validatesDownloadsAndPreservesMatchingCachedValues()
        checksNotificationWindowsAndFreshness()
        formatsTemperatureTicksRainAndCurrentLabel()
        formatsRainTimelineScaleLabelsAndSummary()
        computesFourDayPopSameAsWeb()
        usesHourlyForecastWhenCurrentIsStale()
        checksForecastAgeAndBitmapScaling()
        matchesAllDayWeatherSampleCases()
        fillsPrefectureInsideBordersWithoutLeakingToSea()
        buildsRadarBarsWithSnowHourlyOnly()
        formatsThreeHourMaxPopAndLegacyCache()
        formatsTomorrowUmbrellaValueNotice()
        classifiesNowcastColorsStrictly()
        computesNowcastTileAndPixelAtZoom10()
        evaluatesNowcastOutlookAndBoundaries()
        checksNowcastSupportAndReevaluatesCachedSnapshot()
        resolvesWidgetPlaceAndFormatsCurrentLabel()
        checksOneKilometerMovementThresholdAndRounding()
        resolvesJmaAreaFromSmallAreaJsonFragment()
        println("Kotlin: 気温、雨・雪、猫の表情、積算区間、日付またぎ、キャッシュ、通知時間帯、dayWeather全見本、塗りつぶし、レーダー棒、値表示通知、0℃軸・鮮度判定、ナウキャスト全判定、現在地地点選択・1kmしきい値・area.json判定の全26項目に合格")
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
        val hours = mapOf(
            now to WidgetHour(4.5, 0, true),
            now.plusHours(2) to WidgetHour(4.5, 0, true),
            now.plusHours(3) to WidgetHour(Double.NaN, 3, true),
            now.minusHours(18) to WidgetHour(-10.0, 73, false),
        )
        val series = temperatureSeries(hours, now)
        check(series.future[1] == null && series.past[6]?.temperature == -10.0)
        check(series.highest == IndexedValue(0, 4.5) && series.lowest == series.highest)
        check(temperatureSeries(emptyMap(), now).highest == null)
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
        check(forecast.radarBarChart(now).bars.all { it.rainRate == null && it.snowRate == null })
        data.getJSONObject("current").remove("time")
        data.getJSONObject("hourly").remove("temperature_2m")
        data.remove("minutely_15")
        val old = NativeForecast(data)
        check(old.widgetCurrent() == null && old.widgetTemperatures(anchor).highest == null)
        check(old.radarBarChart(now).bars.all { it.rainRate == null && it.snowRate == null })
        check(old.smallWeather(now).probability == "—")
        check(old.tomorrowUmbrella("東京駅", now) == null)
        check(old.tomorrowUmbrella("東京駅", now.plusSeconds(86400)) == null)
    }

    private fun timelineKeepsHourlyCoverageAcrossMidnight() {
        val now = LocalDateTime.parse("2026-12-01T23:37")
        val midnight = now.toLocalDate().plusDays(1).atStartOfDay()
        val hourlyRain = mapOf(midnight.plusHours(2) to 1.0, midnight.plusHours(3) to 0.0)
        val timeline = rainTimeline(now, hourlyRain)
        check(timeline.bars.first() == RainBar(0, 23, null, midnight.minusHours(1)))
        check(timeline.bars.last().end == 14 * 60)
        check(timeline.bars.zipWithNext().all { (a, b) -> a.end == b.start })
        check(timeline.bars.first { it.start == 83 } == RainBar(83, 143, 1.0, midnight.plusHours(1)))
        check(timeline.timelineSummary() == "14時間の最大 1.0mm/h")
        check(rainTimeline(now, emptyMap()).timelineSummary() == "降水データなし")
    }

    private val sampleTime = Instant.parse("2026-12-01T14:30:00Z")

    private fun response() = JSONObject("""
        {"timezone":"Asia/Tokyo",
         "current":{"time":"2026-12-01T23:30","temperature_2m":3,"weather_code":73,"is_day":0,
            "wind_speed_10m":2,"rain":0,"showers":0,"snowfall":0},
         "hourly":{"time":["2026-12-01T23:00","2026-12-02T00:00","2026-12-02T01:00"],
            "temperature_2m":[3,2,1],"weather_code":[73,73,73],"is_day":[0,0,0],
            "rain":[0,0,0],"showers":[0,0,0],"snowfall":[0,1,3],"precipitation_probability":[99,60,80]},
         "daily":{"time":["2026-12-01","2026-12-02"],"weather_code":[73,73],"temperature_2m_max":[5,4],
            "temperature_2m_min":[0,-1],"precipitation_probability_max":[99,85],"rain_sum":[0,0],"showers_sum":[0,0]}}
    """.trimIndent())

    private fun separatesRainShowersAndSnow() {
        val payload = response()
        val snow = NativeForecast.downloaded(payload)
        check(snow.rainTimeline(sampleTime).timelineSummary() == "14時間の最大 雪3.0cm/h")
        check(snow.tomorrowUmbrella("東京駅", sampleTime) == null)
        check(snow.radarBarChart(sampleTime).bars.mapNotNull { it.rainRate }.all { it == 0.0 })
        payload.getJSONObject("hourly").getJSONArray("showers").put(2, 0.4)
        payload.getJSONObject("daily").getJSONArray("showers_sum").put(1, 0.2)
        val mixed = NativeForecast.downloaded(payload)
        check(mixed.rainTimeline(sampleTime).timelineSummary(3) == "3時間最大 雨0.4mm/h・雪3.0cm/h")
        val notice = checkNotNull(mixed.tomorrowUmbrella("東京駅", sampleTime))
        check(notice.title == "東京駅の明日の降水確率 最大85%")
        check(notice.body == "Open-Meteo の数値予報: 明日の降水確率 最大85%（降水量 0.2mm）")
        check(!notice.body.contains("見込み") && !notice.body.contains("傘が必要"))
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

    private fun usesBeginningOfAccumulationForProbability() {
        val data = response()
        val hourly = data.getJSONObject("hourly")
        hourly.getJSONArray("showers").put(2, 0.3)
        val forecast = NativeForecast.downloaded(data)
        val timeline = forecast.rainTimeline(sampleTime)
        val wet = timeline.bars.first { (it.rate ?: 0.0) > 0.0 }
        check(wet.intervalStart == LocalDateTime.parse("2026-12-02T00:00"))
        check(forecast.smallWeather(sampleTime).probability == "60%")
        val later = Instant.parse("2026-12-01T15:00:00Z")
        check(forecast.smallWeather(later).probability == "80%")
        val afterEnd = forecast.rainTimeline(Instant.parse("2026-12-01T16:00:00Z"))
        check(afterEnd.bars.none { (it.rate ?: 0.0) > 0.0 })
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

    private fun formatsTemperatureTicksRainAndCurrentLabel() {
        check(temperatureAxisTicks(3.0, 12.0) == listOf(15.0, 10.0, 5.0, 0.0))
        check(temperatureAxisTicks(25.0, 34.0) == listOf(35.0, 30.0, 25.0))
        check(temperatureAxisTicks(26.0, 29.0) == listOf(30.0, 28.0, 26.0))
        check(temperatureAxisTicks(-34.0, -25.0) == listOf(-25.0, -30.0, -35.0))
        check(temperatureAxisTicks(-12.0, -2.0) == listOf(0.0, -5.0, -10.0, -15.0))
        check(temperatureAxisTicks(-14.0, -6.0) == listOf(-5.0, -10.0, -15.0))
        check(temperatureAxisTicks(5.1, 14.3) == listOf(15.0, 10.0, 5.0))
        check(temperatureAxisTicks(-3.0, 6.0) == listOf(10.0, 5.0, 0.0, -5.0))
        check(temperatureAxisTicks(-1.5, 4.5) == listOf(6.0, 4.0, 2.0, 0.0, -2.0))
        check(temperatureAxisTicks(18.0, 19.0) == listOf(20.0, 18.0, 16.0))
        check(temperatureAxisTicks(0.0, 0.0) == listOf(4.0, 2.0, 0.0))
        check(temperatureAxisTicks(-5.0, 30.0) == listOf(40.0, 20.0, 0.0, -20.0))
        check(temperatureAxisTicks(0.0, 32.0) == listOf(40.0, 20.0, 0.0))
        check(formatHourRain(null) == null && formatHourRain(0.49) == null)
        check(formatHourRain(0.5) == "1mm" && formatHourRain(2.6) == "3mm")
        check(formatHourSnow(null) == null && formatHourSnow(0.49) == null)
        check(formatHourSnow(0.5) == "1cm" && formatHourSnow(2.6) == "3cm")
        check(formatHourProbability(null) == null && formatHourProbability(-1) == null && formatHourProbability(101) == null)
        check(formatHourProbability(0) == "0%" && formatHourProbability(80) == "80%")
        val data = response()
        val hourly = data.getJSONObject("hourly")
        hourly.getJSONArray("rain").put(1, 0.8)
        hourly.getJSONArray("showers").put(1, 0.7)
        val forecast = NativeForecast(data)
        val series = forecast.widgetTemperatures(LocalDateTime.parse("2026-12-01T23:30"))
        check(series.future[1]?.rain == 1.5)
        check(series.future[1]?.snow == 1.0)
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
        check(formatSnowRate(1.5) == "1.5cm/h" && formatSnowRate(12.3) == "12cm/h")
        check(formatScaleTick(1.0) == "1" && formatScaleTick(0.5) == "0.5")

        val now = LocalDateTime.parse("2026-12-01T22:15")
        check(rainTimelineAxisLabels(now, includeMid = true) == listOf(0 to "22時", 300 to "3時", 600 to "8時", 840 to "12時"))
        check(rainTimelineAxisLabels(now, includeMid = false) == listOf(0 to "22時", 420 to "5時", 840 to "12時"))

        val upcoming = rainTimeline(
            now,
            mapOf(now.plusMinutes(45).withMinute(0).plusMinutes(60) to 1.5),
        )
        check(upcoming.timelineSummary() == "14時間の最大 1.5mm/h")
        val snowOnly = rainTimeline(
            now,
            emptyMap(),
            mapOf(now.plusHours(2).truncatedTo(ChronoUnit.HOURS) to 2.0),
        )
        check(snowOnly.timelineSummary() == "14時間の最大 雪2.0cm/h")
        val dry = rainTimeline(
            now,
            (0L..15L).associate { now.truncatedTo(ChronoUnit.HOURS).plusHours(it) to 0.0 },
        )
        check(dry.timelineSummary() == "14時間の最大 0.0mm/h")
        check(dry.copy(maxProbability = 74).timelineSummary() == "降水確率 最大74%")
        val partial = RainTimeline(now, listOf(RainBar(0, 60, 0.0, now), RainBar(60, 840, null, now.plusHours(1))))
        check(partial.timelineSummary() == "一部データなし")
        val faint = RainTimeline(now, listOf(RainBar(0, 60, 0.2, now), RainBar(60, 840, null, now.plusHours(1))))
        check(faint.timelineSummary() == "14時間の最大 0.2mm/h")
    }

    private fun computesFourDayPopSameAsWeb() {
        val day = "2026-12-11"
        val dayStart = LocalDateTime.parse("${day}T00:00")
        val times = (0L..25L).map { dayStart.plusHours(it).toString() }
        val probs = (0..25).map { idx ->
            when (idx) {
                0 -> 80
                14 -> 77
                25 -> 95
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
        check(days[1].rain == 95.0)
    }

    private fun usesHourlyForecastWhenCurrentIsStale() {
        val forecast = NativeForecast.downloaded(response())
        val beforeCutoff = Instant.parse("2026-12-01T15:14:00Z")
        check(forecast.smallWeather(beforeCutoff).temperature == "3°")
        check(forecast.widgetCurrent(beforeCutoff) == "予報 3.0℃（23:30）")

        val atCutoff = Instant.parse("2026-12-01T15:15:00Z")
        check(forecast.smallWeather(atCutoff).temperature == "2°")
        check(forecast.widgetCurrent(atCutoff) == "予報 2.0℃（00:00）")

        val nextHour = Instant.parse("2026-12-01T16:00:00Z")
        check(forecast.smallWeather(nextHour).temperature == "1°")
        check(forecast.widgetCurrent(nextHour) == "予報 1.0℃（01:00）")

        val outOfRange = Instant.parse("2026-12-01T18:00:00Z")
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

    private fun matchesAllDayWeatherSampleCases() {
        val lines = File("dev-samples/day-weather-cases.txt").readLines(Charsets.UTF_8)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
        check(lines.size == 22)
        for (line in lines) {
            val parts = line.split("|")
            check(parts.size == 5) { "見本の列数が不正: $line" }
            val codes = parts[0].split(",").map { it.trim().takeIf(String::isNotEmpty)?.toInt() }
            val expectedMain = parts[1]
            val expectedJoin = parts[2]
            val expectedSub = parts[3]
            val expectedThunder = parts[4] == "1"
            val result = dayWeather(codes)
            if (expectedMain == "-") {
                check(result == null) { "まとめなしを期待: $line -> $result" }
            } else {
                check(result != null) { "まとめありを期待: $line" }
                check(result.main.key == expectedMain) { "main 不一致: $line -> $result" }
                check((result.join ?: "-") == expectedJoin) { "join 不一致: $line -> $result" }
                check((result.sub?.key ?: "-") == expectedSub) { "sub 不一致: $line -> $result" }
                check(result.thunder == expectedThunder) { "thunder 不一致: $line -> $result" }
            }
        }

        // dayIconPlan: 雷置換・単独・のち・時々・一時・まとめなし
        check(dayIconPlan(DayWeather(DayWeatherKind.SUN, null, null, false), 0) == DayIconPlan(DayIconKind.SUN, null, null, false))
        check(dayIconPlan(DayWeather(DayWeatherKind.CLOUD, "のち", DayWeatherKind.RAIN, true), 61) == DayIconPlan(DayIconKind.CLOUD, "のち", DayIconKind.STORM, false))
        check(dayIconPlan(DayWeather(DayWeatherKind.RAIN, "時々", DayWeatherKind.SNOW, true), 61) == DayIconPlan(DayIconKind.STORM, "時々", DayIconKind.SNOW, false))
        check(dayIconPlan(DayWeather(DayWeatherKind.SUN, null, null, true), 0) == DayIconPlan(DayIconKind.SUN, null, null, true))
        check(dayIconPlan(null, 95) == DayIconPlan(DayIconKind.STORM, null, null, false))
        check(dayIconPlan(null, 73) == DayIconPlan(DayIconKind.SNOW, null, null, false))

        // 表示フォーマット・読み上げ文言・アイコンサイズ
        val sat = LocalDate.of(2026, 12, 26)
        check(formatDayDate(sat) == "12/26(土)")
        check(formatDayTemp(8.4, narrow = false) == "8℃")
        check(formatDayTemp(8.4, narrow = true) == "8°")
        check(formatDayTemp(Double.NaN, narrow = false) == "―")
        val summary = DayWeather(DayWeatherKind.SUN, "のち", DayWeatherKind.SNOW, false)
        check(formatDayAccessibility(sat, summary, 73, 8.0, 3.0, 60.0) == "12月26日 土曜日、晴れのち雪、最高8度、最低3度、降水確率60%")
        val thunderSummary = DayWeather(DayWeatherKind.CLOUD, "一時", DayWeatherKind.RAIN, true)
        check(formatDayAccessibility(sat, thunderSummary, 95, 10.0, 4.0, 70.0) == "12月26日 土曜日、くもり一時雨、雷の可能性、最高10度、最低4度、降水確率70%")
        check(fourDayIconDp(260f, 126f, compact = false) in 52..60)
        check(fourDayIconDp(240f, 76f, compact = true) in 24..34)
    }

    private fun fillsPrefectureInsideBordersWithoutLeakingToSea() {
        // 7x5 の格子: 周りは海、陸は (1..5, 1..3)、x=3 に県境線
        val w = 7
        val h = 5
        val isLand = BooleanArray(w * h)
        val isBorder = BooleanArray(w * h)
        for (y in 1..3) {
            for (x in 1..5) {
                isLand[y * w + x] = true
            }
        }
        for (y in 1..3) {
            isBorder[y * w + 3] = true
        }
        // 東京駅を想定した単一画素基準ではなく純粋格子テスト
        val fromLeft = fillPrefecture(w, h, 1, 2, isLand, isBorder)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val expected = y in 1..3 && x in 1..2
                check(fromLeft[y * w + x] == expected) { "left fill mismatch at ($x,$y)" }
            }
        }
        // 開始点が境界線 (3,2) 上のとき、近くの陸の画素から塗りつぶし、海にも反対側にも出ない
        val fromBorder = fillPrefecture(w, h, 3, 2, isLand, isBorder)
        check(fromBorder[2 * w + 2] || fromBorder[2 * w + 4])
        check(!(fromBorder[2 * w + 2] && fromBorder[2 * w + 4]))
        check(!fromBorder[2 * w + 3])
        check(!fromBorder[0])
        // 海の上から開始したら塗らない
        val fromSea = fillPrefecture(w, h, 0, 0, isLand, isBorder)
        check(fromSea.none { it })
        // 全面海なら塗らない
        val allSea = fillPrefecture(w, h, 3, 2, BooleanArray(w * h), BooleanArray(w * h))
        check(allSea.none { it })
        // 陸があっても全部境界線なら塗らない
        val allBorder = fillPrefecture(w, h, 3, 2, BooleanArray(w * h) { true }, BooleanArray(w * h) { true })
        check(allBorder.none { it })
    }

    private fun buildsRadarBarsWithSnowHourlyOnly() {
        val now = LocalDateTime.parse("2026-12-26T14:30")
        val hRain = mapOf(
            now.truncatedTo(ChronoUnit.HOURS) to 0.4,
            now.truncatedTo(ChronoUnit.HOURS).plusHours(1) to 1.0,
            now.truncatedTo(ChronoUnit.HOURS).plusHours(2) to 1.2,
            now.truncatedTo(ChronoUnit.HOURS).plusHours(3) to 0.0,
        )
        val hSnow = mapOf(
            now.truncatedTo(ChronoUnit.HOURS).plusHours(1) to 0.5,
            now.truncatedTo(ChronoUnit.HOURS).plusHours(2) to 0.0,
            now.truncatedTo(ChronoUnit.HOURS).plusHours(3) to 2.0,
        )
        val hPop = mapOf(
            now.truncatedTo(ChronoUnit.HOURS).plusHours(1) to 30.0, // 15:00（14:00〜15:00）
            now.truncatedTo(ChronoUnit.HOURS).plusHours(2) to 60.0, // 16:00（15:00〜16:00、+1時間）
            now.truncatedTo(ChronoUnit.HOURS).plusHours(3) to 80.0, // 17:00（16:00〜17:00、+2時間）
            now.truncatedTo(ChronoUnit.HOURS).plusHours(4) to 90.0, // 18:00（17:00〜18:00、+3時間）
        )
        val chart = radarChartBars(now, hRain, hSnow, hPop)
        check(chart.bars.first().startMinute == -60 && chart.bars.last().endMinute == 180)
        check(chart.bars.zipWithNext().all { (a, b) -> a.endMinute == b.startMinute })
        // 現在時刻をまたぐ区間は過去と未来に分割する
        val currentPast = chart.bars.first { it.startMinute == -30 && it.endMinute == 0 }
        val currentFuture = chart.bars.first { it.startMinute == 0 && it.endMinute == 30 }
        check(currentPast.past && currentPast.rainRate == 1.0 && currentPast.snowRate == 0.5)
        check(!currentFuture.past && currentFuture.rainRate == 1.0 && currentFuture.snowRate == 0.5)
        val hourRain = chart.bars.first { it.startMinute == 30 && it.endMinute == 90 }
        check(hourRain.rainRate == 1.2 && hourRain.snowRate == 0.0)
        val hourSnow = chart.bars.first { it.startMinute == 90 && it.endMinute == 150 }
        check(hourSnow.rainRate == 0.0 && hourSnow.snowRate == 2.0)
        check(chart.hourlyPop == mapOf(1 to 60, 2 to 80, 3 to 90))

        // 平方根スケール・表示サイズ境界
        check(radarBarHeightFraction(0.0) == 0f)
        check(radarBarHeightFraction(30.0) == 1f)
        check(radarBarHeightFraction(50.0) == 1f)
        check(radarBarHeightFraction(7.5) in 0.49f..0.51f)
        check(showRadarGraph(220f, 105f) && !showRadarGraph(219f, 120f) && !showRadarGraph(280f, 104f))
    }

    private fun formatsThreeHourMaxPopAndLegacyCache() {
        val tokyo = WeatherPlace("東京駅", 35.6812, 139.7671, "130000", "130010", "1310100")
        check(WidgetRadar.supported(tokyo))

        fun buildForecast(pop: Int, withLegacyMinutely: Boolean): NativeForecast {
            val legacy = if (withLegacyMinutely) {
                ""","minutely_15":{"time":["2026-12-26T14:15"],"rain":[5],"showers":[0],"snowfall":[0]}"""
            } else ""
            val data = JSONObject("""
                {"timezone":"Asia/Tokyo",
                 "current":{"time":"2026-12-26T14:00","temperature_2m":10,"weather_code":3,"is_day":1,
                    "wind_speed_10m":2,"rain":0,"showers":0,"snowfall":0},
                 "hourly":{"time":["2026-12-26T14:00","2026-12-26T15:00","2026-12-26T16:00","2026-12-26T17:00"],
                    "temperature_2m":[10,10,10,10],"weather_code":[3,3,3,3],"is_day":[1,1,1,1],
                    "rain":[0,0,0,0],"showers":[0,0,0,0],"snowfall":[0,0,0,0],
                    "precipitation_probability":[10,15,$pop,20]}$legacy,
                 "daily":{"time":["2026-12-26"],"weather_code":[3],"temperature_2m_max":[12],
                    "temperature_2m_min":[8],"precipitation_probability_max":[$pop],"rain_sum":[0],"showers_sum":[0],"snowfall_sum":[0]}}
            """.trimIndent())
            return NativeForecast.downloaded(data)
        }
        val t = Instant.parse("2026-12-26T05:00:00Z")
        check(buildForecast(60, withLegacyMinutely = false).threeHourMaxPop(t) == 60)
        // 古い保存データに minutely_15 が残っていても壊れず、値も使わない
        val legacy = buildForecast(20, withLegacyMinutely = true)
        check(legacy.threeHourMaxPop(t) == 20)
        check(legacy.radarBarChart(t).bars.all { (it.rainRate ?: 0.0) == 0.0 })
        check(legacy.rainTimeline(t).bars.all { (it.rate ?: 0.0) == 0.0 })
    }

    private fun formatsTomorrowUmbrellaValueNotice() {
        check(tomorrowUmbrellaTitle("東京駅", 70.0) == "東京駅の明日の降水確率 最大70%")
        check(tomorrowUmbrellaMessage(rain = 0.0, snow = 0.5, probability = 70.0) ==
            "Open-Meteo の数値予報: 明日の降水確率 最大70%（降雪量 0.5cm）")
        check(tomorrowUmbrellaMessage(rain = 0.0, snow = 0.49, probability = 90.0) == null)
        check(tomorrowUmbrellaMessage(rain = 0.0, snow = 1.0, probability = 69.0) == null)
        check(tomorrowUmbrellaMessage(rain = 0.5, snow = 1.0, probability = 80.0) ==
            "Open-Meteo の数値予報: 明日の降水確率 最大80%（降水量 0.5mm・降雪量 1.0cm）")
        check(tomorrowUmbrellaMessage(rain = 0.5, snow = 0.0, probability = 80.0) ==
            "Open-Meteo の数値予報: 明日の降水確率 最大80%（降水量 0.5mm）")
        for (body in listOfNotNull(
            tomorrowUmbrellaMessage(0.0, 0.5, 70.0),
            tomorrowUmbrellaMessage(0.5, 1.0, 80.0),
            tomorrowUmbrellaMessage(0.5, 0.0, 80.0),
        )) {
            check(body.contains("Open-Meteo"))
            check(!body.contains("見込み") && !body.contains("傘が必要"))
        }

        val data = response()
        data.getJSONObject("daily").put("snowfall_sum", JSONArray("[0, 0.8]"))
        val forecast = NativeForecast.downloaded(data)
        val notice = checkNotNull(forecast.tomorrowUmbrella("東京駅", sampleTime))
        check(notice.title == "東京駅の明日の降水確率 最大85%")
        check(notice.body == "Open-Meteo の数値予報: 明日の降水確率 最大85%（降雪量 0.8cm）")
    }

    private fun classifiesNowcastColorsStrictly() {
        val expected = listOf(
            listOf(0, 0, 0, 0) to (0 to "降水なし"),
            listOf(255, 255, 255, 0) to (0 to "降水なし"),
            listOf(12, 34, 56, 0) to (0 to "降水なし"),
            listOf(242, 242, 255, 255) to (1 to "0〜1mm/h未満"),
            listOf(160, 210, 255, 255) to (2 to "1〜5mm/h"),
            listOf(33, 140, 255, 255) to (3 to "5〜10mm/h"),
            listOf(0, 65, 255, 255) to (4 to "10〜20mm/h"),
            listOf(250, 245, 0, 255) to (5 to "20〜30mm/h"),
            listOf(255, 153, 0, 255) to (6 to "30〜50mm/h"),
            listOf(255, 40, 0, 255) to (7 to "50〜80mm/h"),
            listOf(180, 0, 104, 255) to (8 to "80mm/h以上"),
        )
        for ((rgba, want) in expected) {
            val actual = checkNotNull(classifyNowcastPixel(rgba[0], rgba[1], rgba[2], rgba[3])) { "色一致失敗: $rgba" }
            check(actual.level == want.first && actual.label == want.second)
            val argb = (rgba[3] shl 24) or (rgba[0] shl 16) or (rgba[1] shl 8) or rgba[2]
            check(classifyNowcastArgb(argb) == actual)
        }
        val rejected = listOf(
            listOf(160, 210, 254, 255), // 近い色
            listOf(160, 210, 255, 128), // 半透明
            listOf(255, 255, 255, 255), // 不透明白
            listOf(0, 0, 0, 255),       // 不透明黒
            listOf(242, 242, 255, 254), // alpha 254
            listOf(-1, 0, 0, 255),
            listOf(0, 0, 256, 255),
        )
        for (rgba in rejected) {
            check(classifyNowcastPixel(rgba[0], rgba[1], rgba[2], rgba[3]) == null) { "不明を期待: $rgba" }
        }
    }

    private fun computesNowcastTileAndPixelAtZoom10() {
        fun independent(lat: Double, lon: Double): NowcastTileCoord {
            val n = 1024
            val rad = lat * Math.PI / 180.0
            val xf = ((lon + 180.0) / 360.0) * n
            val yf = ((1.0 - kotlin.math.asinh(kotlin.math.tan(rad)) / Math.PI) / 2.0) * n
            val x = kotlin.math.floor(xf).toInt().coerceIn(0, n - 1)
            val y = kotlin.math.floor(yf).toInt().coerceIn(0, n - 1)
            val px = kotlin.math.floor((xf - x) * 256.0).toInt().coerceIn(0, 255)
            val py = kotlin.math.floor((yf - y) * 256.0).toInt().coerceIn(0, 255)
            return NowcastTileCoord(10, x, y, px, py)
        }
        val points = listOf(
            Triple(35.68124, 139.76715, 909 to 403), // 東京駅
            Triple(43.068661, 141.350755, 914 to 376), // 札幌駅
            Triple(26.2124, 127.6809, 875 to 434), // 那覇
            Triple(0.0, 0.0, 512 to 512),
            Triple(0.0, -180.0, 0 to 512),
            Triple(0.0, 180.0, 1023 to 512),
        )
        for ((lat, lon, xy) in points) {
            val actual = checkNotNull(latLonToNowcastTile(lat, lon))
            check(actual == independent(lat, lon))
            check(actual.x == xy.first && actual.y == xy.second)
            check(actual.px in 0..255 && actual.py in 0..255)
        }
        check(latLonToNowcastTile(90.0, 0.0) == null)
        check(latLonToNowcastTile(35.0, 181.0) == null)
        check(latLonToNowcastTile(Double.NaN, 139.0) == null)
    }

    private fun evaluatesNowcastOutlookAndBoundaries() {
        val base = Instant.parse("2026-12-04T01:15:00Z") // JST 10:15
        val baseMs = base.toEpochMilli()
        val minute = 60_000L
        fun frameAt(offsetMin: Long, b: Instant = base): RadarFrame {
            val v = b.plusMillis(offsetMin * minute)
            return RadarFrame("b", "v$offsetMin", b, v, "none")
        }
        val n1 = listOf(frameAt(-10, base.minusMillis(10 * minute)), frameAt(-5, base.minusMillis(5 * minute)), frameAt(0))
        val n2 = (1L..12L).map { frameAt(it * 5) } + listOf(frameAt(65))
        val selected = selectNowcastPointFrames(n1, n2)
        check(selected.size == 13)
        check(selected.first().validTime == base)
        check(selected.last().validTime == base.plusMillis(60 * minute))

        val l = NOWCAST_LEVELS
        // start: 10:35 に 1〜5mm/h
        val startLevels = selected.indices.map { if (it == 4) l[2] else l[0] }
        val start = evaluateNowcastOutlook(selected, startLevels, baseMs)
        check(start.kind == NowcastKind.START && start.targetTimeMs == baseMs + 20 * minute)
        val notice = checkNotNull(nowcastRainNotification("東京駅", start))
        check(notice.title == "東京駅: 10:35に雨や雪の予測")
        check(notice.body == "気象庁 降水ナウキャスト（10:15発表）で、10:35に1mm/h以上の予測です。")
        check(formatNowcastWidgetSummary(start, 40) == "10:35に1mm/h以上の予測")

        // stop: 現在1〜5mm/h、10:35に0〜1mm/h未満
        val stopLevels = selected.indices.map { if (it < 4) l[2] else l[1] }
        val stop = evaluateNowcastOutlook(selected, stopLevels, baseMs)
        check(stop.kind == NowcastKind.STOP && stop.targetTimeMs == baseMs + 20 * minute)
        check(nowcastRainNotification("東京駅", stop) == null)
        check(formatNowcastWidgetSummary(stop, 40) == "10:35に1mm/h未満の予測")

        // 0〜1mm/h未満は none
        val drizzle = List(selected.size) { l[1] }
        val none = evaluateNowcastOutlook(selected, drizzle, baseMs)
        check(none.kind == NowcastKind.NONE && none.untilTimeMs == baseMs + 60 * minute)
        check(formatNowcastWidgetSummary(none, 40) == "11:15まで1mm/h以上の予測なし")

        // continues
        val wet = List(selected.size) { l[3] }
        val continues = evaluateNowcastOutlook(selected, wet, baseMs)
        check(continues.kind == NowcastKind.CONTINUES && continues.untilTimeMs == baseMs + 60 * minute)
        check(formatNowcastWidgetSummary(continues, 40) == "11:15まで1mm/h以上が続く予測")

        // 1mm/h の境目（level 1→2 start、level 2→1 stop）
        check(evaluateNowcastOutlook(selected, selected.indices.map { if (it == 1) l[2] else l[1] }, baseMs).kind == NowcastKind.START)
        check(evaluateNowcastOutlook(selected, selected.indices.map { if (it == 0) l[2] else l[1] }, baseMs).kind == NowcastKind.STOP)

        // 1コマでも不明なら unknown
        val withUnknown: MutableList<NowcastLevel?> = startLevels.toMutableList<NowcastLevel?>().apply { this[7] = null }
        check(evaluateNowcastOutlook(selected, withUnknown, baseMs).kind == NowcastKind.UNKNOWN)
        check(nowcastRainNotification("東京駅", evaluateNowcastOutlook(selected, withUnknown, baseMs)) == null)

        // basetime 20分ちょうど有効、20分+1msは unknown
        check(evaluateNowcastOutlook(selected, drizzle, baseMs + 20 * minute).kind == NowcastKind.NONE)
        check(evaluateNowcastOutlook(selected, drizzle, baseMs + 20 * minute + 1).kind == NowcastKind.UNKNOWN)

        // 現在コマ無し・先コマ無し → unknown
        check(evaluateNowcastOutlook(selected, drizzle, baseMs - 1).kind == NowcastKind.UNKNOWN)
        check(evaluateNowcastOutlook(listOf(selected.first()), listOf(l[0]), baseMs).kind == NowcastKind.UNKNOWN)

        // 60分より先を言わない（65分先に雨があっても none）
        val extended = selected + listOf(frameAt(65))
        val extendedLevels = drizzle + listOf(l[4])
        val capped = evaluateNowcastOutlook(extended, extendedLevels, baseMs)
        check(capped.kind == NowcastKind.NONE && capped.untilTimeMs == baseMs + 60 * minute)
    }

    private fun checksNowcastSupportAndReevaluatesCachedSnapshot() {
        val shinjuku = WeatherPlace("新宿区", 35.69, 139.70, "130000", "130010", "1310400")
        val partialOffice = WeatherPlace("試験", 35.69, 139.70, "130000", null, null)
        val noCodes = WeatherPlace("未解決", 35.69, 139.70, null, null, null)
        val paris = WeatherPlace("Paris", 48.8566, 2.3522, null, null, null)
        val outsideWithCode = WeatherPlace("国外", 48.8566, 2.3522, "130000", "130010", "1310400")
        check(isNowcastSupported(shinjuku))
        check(isNowcastSupported(partialOffice))
        check(!isNowcastSupported(noCodes))
        check(!isNowcastSupported(paris))
        check(!isNowcastSupported(outsideWithCode))

        val baseMs = Instant.parse("2026-12-04T01:15:00Z").toEpochMilli() // JST 10:15
        val minute = 60_000L
        // 10:15=0, 10:20=0, 10:25=1〜5, 10:30=1〜5, 10:35以降=0
        val samples = (0..12).map { i ->
            val level = if (i in 2..3) NOWCAST_LEVELS[2] else NOWCAST_LEVELS[0]
            NowcastSample(baseMs, baseMs + i * 5 * minute, level)
        }
        val cache = NowcastCache(shinjuku.key, baseMs, samples)
        val encoded = encodeNowcastCache(cache)
        val decoded = checkNotNull(decodeNowcastCache(encoded))
        check(decoded == cache)
        check(decodeNowcastCache(null) == null && decodeNowcastCache("{broken") == null)

        // 10:15時点: 10:25に1mm/h以上（start）
        val at0 = evaluateNowcastCache(decoded, shinjuku.key, baseMs)
        check(at0.kind == NowcastKind.START && formatNowcastWidgetSummary(at0, 50) == "10:25に1mm/h以上の予測")
        // 10:25時点: 10:35に1mm/h未満（stop）へ保存済みのまま選び直される
        val at10 = evaluateNowcastCache(decoded, shinjuku.key, baseMs + 10 * minute)
        check(at10.kind == NowcastKind.STOP && formatNowcastWidgetSummary(at10, 50) == "10:35に1mm/h未満の予測")
        // 地点キー不一致: unknown → 3時間の降水確率フォールバック
        val wrongPlace = evaluateNowcastCache(decoded, "0.0,0.0", baseMs)
        check(wrongPlace.kind == NowcastKind.UNKNOWN)
        check(formatNowcastWidgetSummary(wrongPlace, 60) == "3時間の降水確率 最大60%")
        check(formatNowcastWidgetSummary(wrongPlace, null) == "降水データなし")
        // 発表から20分超: unknown → フォールバック
        val expired = evaluateNowcastCache(decoded, shinjuku.key, baseMs + 20 * minute + 1)
        check(expired.kind == NowcastKind.UNKNOWN)
        check(formatNowcastWidgetSummary(expired, 30) == "3時間の降水確率 最大30%")
        check(formatNowcastWidgetSummary(NowcastOutlook(NowcastKind.OUTSIDE), null) == "降水データなし")
    }

    private fun resolvesWidgetPlaceAndFormatsCurrentLabel() {
        val current = WeatherPlace("新宿区", 35.6938, 139.7034, "130000", "130010", "1310400")
        val defaultPlace = WeatherPlace("東京駅", 35.6812, 139.7671, "130000", "130010", "1310100")
        val work = WeatherPlace("職場", 35.6586, 139.7454, "130000", "130010", "1310300")
        val registered = mapOf("default" to defaultPlace, "work" to work)

        // "" はアプリ全体設定に従う
        check(resolveWidgetPlace(WIDGET_PLACE_AUTO, WidgetLocationMode.CURRENT, true, current, defaultPlace, registered) ==
            ResolvedWidgetPlace(current, isCurrentLocation = true))
        check(resolveWidgetPlace(WIDGET_PLACE_AUTO, WidgetLocationMode.DEFAULT, true, current, defaultPlace, registered) ==
            ResolvedWidgetPlace(defaultPlace, isCurrentLocation = false))
        // 許可なし・取り消し後は古い currentPlace を出し続けない
        check(resolveWidgetPlace(WIDGET_PLACE_AUTO, WidgetLocationMode.CURRENT, false, current, defaultPlace, registered) ==
            ResolvedWidgetPlace(defaultPlace, isCurrentLocation = false))
        // 現在地が未取得なら起動時の地点にフォールバック
        check(resolveWidgetPlace(WIDGET_PLACE_AUTO, WidgetLocationMode.CURRENT, true, null, defaultPlace, registered) ==
            ResolvedWidgetPlace(defaultPlace, isCurrentLocation = false))
        check(resolveWidgetPlace(WIDGET_PLACE_AUTO, WidgetLocationMode.CURRENT, true, null, null, registered) == null)

        // "@current" は全体設定が DEFAULT でも現在地を使う（許可なし・未取得なら起動時の地点）
        check(resolveWidgetPlace(WIDGET_PLACE_CURRENT, WidgetLocationMode.DEFAULT, true, current, defaultPlace, registered) ==
            ResolvedWidgetPlace(current, isCurrentLocation = true))
        check(resolveWidgetPlace(WIDGET_PLACE_CURRENT, WidgetLocationMode.DEFAULT, false, current, defaultPlace, registered) ==
            ResolvedWidgetPlace(defaultPlace, isCurrentLocation = false))
        check(resolveWidgetPlace(WIDGET_PLACE_CURRENT, WidgetLocationMode.DEFAULT, true, null, defaultPlace, registered) ==
            ResolvedWidgetPlace(defaultPlace, isCurrentLocation = false))

        // "@default" は全体設定が CURRENT でも起動時の地点を使う
        check(resolveWidgetPlace(WIDGET_PLACE_DEFAULT, WidgetLocationMode.CURRENT, true, current, defaultPlace, registered) ==
            ResolvedWidgetPlace(defaultPlace, isCurrentLocation = false))

        // 登録 id / 削除済み id
        check(resolveWidgetPlace("work", WidgetLocationMode.CURRENT, true, current, defaultPlace, registered) ==
            ResolvedWidgetPlace(work, isCurrentLocation = false))
        check(resolveWidgetPlace("deleted-id", WidgetLocationMode.CURRENT, true, current, defaultPlace, registered) ==
            ResolvedWidgetPlace(defaultPlace, isCurrentLocation = false))

        check(widgetWantsCurrentLocation(WIDGET_PLACE_AUTO, WidgetLocationMode.CURRENT))
        check(!widgetWantsCurrentLocation(WIDGET_PLACE_AUTO, WidgetLocationMode.DEFAULT))
        check(widgetWantsCurrentLocation(WIDGET_PLACE_CURRENT, WidgetLocationMode.DEFAULT))
        check(!widgetWantsCurrentLocation(WIDGET_PLACE_DEFAULT, WidgetLocationMode.CURRENT))
        check(!widgetWantsCurrentLocation("work", WidgetLocationMode.CURRENT))

        // 地点名の目印
        check(formatWidgetPlaceName("新宿区", isCurrentLocation = false) == "新宿区")
        check(formatWidgetPlaceName("新宿区", isCurrentLocation = true, compact = false) == "現在地 新宿区")
        check(formatWidgetPlaceName("新宿区", isCurrentLocation = true, compact = true) == "📍新宿区")
        check(formatWidgetPlaceName("現在地（新宿区）", isCurrentLocation = true, compact = false) == "現在地 新宿区")
        check(formatWidgetPlaceName("現在地（新宿区）", isCurrentLocation = true, compact = true) == "📍新宿区")
        check(formatWidgetPlaceName("現在地 新宿区", isCurrentLocation = true, compact = false) == "現在地 新宿区")
        check(formatWidgetPlaceName("現在地", isCurrentLocation = true, compact = false) == "現在地")
        check(formatWidgetPlaceName("現在地", isCurrentLocation = true, compact = true) == "現在地")

        // キャッシュ参照判定
        check(isPlaceKeyReferenced(defaultPlace.key, defaultPlace, current, listOf(work)))
        check(isPlaceKeyReferenced(current.key, defaultPlace, current, listOf(work)))
        check(isPlaceKeyReferenced(work.key, defaultPlace, current, listOf(work)))
        check(!isPlaceKeyReferenced("35.0,139.0", defaultPlace, current, listOf(work)))
    }

    private fun checksOneKilometerMovementThresholdAndRounding() {
        check(roundCoord4(35.681249) == 35.6812)
        check(roundCoord4(139.767151) == 139.7672)
        check(formatCoord4(35.68) == "35.6800")
        check(formatCoord4(139.767151) == "139.7672")

        val base = WeatherPlace("基準", 35.6812, 139.7671, null, null, null)
        check(shouldUpdateCurrentCoordinates(null, 35.6812, 139.7671))
        check(!shouldUpdateCurrentCoordinates(base, 35.6812, 139.7671))
        // 緯度 0.0089° は約 990m (< 1km)
        val under1km = distanceMeters(base.lat, base.lon, base.lat + 0.0089, base.lon)
        check(under1km < CURRENT_LOCATION_MOVE_THRESHOLD_METERS)
        check(!shouldUpdateCurrentCoordinates(base, base.lat + 0.0089, base.lon))
        // 緯度 0.0091° は約 1012m (>= 1km)
        val over1km = distanceMeters(base.lat, base.lon, base.lat + 0.0091, base.lon)
        check(over1km >= CURRENT_LOCATION_MOVE_THRESHOLD_METERS)
        check(shouldUpdateCurrentCoordinates(base, base.lat + 0.0091, base.lon))
        check(shouldUpdateCurrentCoordinates(base, base.lat + 0.05, base.lon))

        // 10分以内の最後の位置判定
        val now = 2_000_000L
        val tenMin = 10 * 60 * 1000L
        check(isFreshLastKnownLocation(35.68, 139.76, now - tenMin, now))
        check(!isFreshLastKnownLocation(35.68, 139.76, now - tenMin - 1, now))
        check(!isFreshLastKnownLocation(35.68, 139.76, now + 1, now))
        check(!isFreshLastKnownLocation(35.68, 139.76, 0L, now))
        check(!isFreshLastKnownLocation(Double.NaN, 139.76, now, now))
    }

    private fun resolvesJmaAreaFromSmallAreaJsonFragment() {
        val fragment = JSONObject("""
            {
              "offices": {
                "130000": {"name": "東京都"},
                "200000": {"name": "長野県"},
                "040000": {"name": "宮城県"}
              },
              "class10s": {
                "130010": {"parent": "130000"},
                "200020": {"parent": "200000"},
                "040010": {"parent": "040000"}
              },
              "class15s": {
                "130011": {"parent": "130010"},
                "200021": {"parent": "200020"}
              },
              "class20s": {
                "1310400": {"name": "新宿区", "parent": "130011"},
                "2020201": {"name": "松本市東部", "parent": "200021"},
                "2020202": {"name": "松本市西部", "parent": "200021"},
                "0410000": {"name": "仙台市", "parent": "040010"},
                "9990001": {"name": "甲地区", "parent": "130011"},
                "9990002": {"name": "乙地区", "parent": "130011"}
              }
            }
        """.trimIndent())

        // 単一候補
        check(warningAreaCodes(fragment.getJSONObject("class20s"), "13104") == listOf("1310400"))
        check(jmaForecastArea(fragment, "1310400") == JmaDistrict("130000", "130010"))
        check(resolveJmaAreaFromJson(fragment, "13104") ==
            ResolvedJmaArea("新宿区", "130000", "130010", "1310400", ambiguous = false))

        // 政令市で区のコードが見つからないときは市コードへフォールバック
        check(warningAreaCodes(fragment.getJSONObject("class20s"), "04101") == listOf("0410000"))
        check(resolveJmaAreaFromJson(fragment, "04101") ==
            ResolvedJmaArea("仙台市", "040000", "040010", "0410000", ambiguous = false))

        // 複数候補（ambiguous）: office/class10/code を付けず、共通市区町村名を取る
        check(warningAreaCodes(fragment.getJSONObject("class20s"), "20202") == listOf("2020201", "2020202"))
        check(resolveJmaAreaFromJson(fragment, "20202") ==
            ResolvedJmaArea("松本市", null, null, null, ambiguous = true))
        // 共通市区町村名が得られない複数候補は「現在地」
        check(resolveJmaAreaFromJson(fragment, "99900") ==
            ResolvedJmaArea("現在地", null, null, null, ambiguous = true))

        // 見つからない・国外（null / 空 / 未登録）
        check(resolveJmaAreaFromJson(fragment, null) ==
            ResolvedJmaArea("現在地", null, null, null, ambiguous = false))
        check(resolveJmaAreaFromJson(fragment, "") ==
            ResolvedJmaArea("現在地", null, null, null, ambiguous = false))
        check(resolveJmaAreaFromJson(fragment, "88888") ==
            ResolvedJmaArea("現在地", null, null, null, ambiguous = false))

        // area.json の7日キャッシュ鮮度境界
        val now = 10_000_000_000L
        val sevenDays = 7L * 24 * 60 * 60 * 1000
        check(isAreaCacheFresh(now, now - sevenDays))
        check(!isAreaCacheFresh(now, now - sevenDays - 1))
        check(!isAreaCacheFresh(now, now + 1))
        check(!isAreaCacheFresh(now, 0L))
    }
}
