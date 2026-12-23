package jp.tngm.sorayomi

import org.json.JSONArray
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale
import kotlin.math.abs

private const val HOUR_SECONDS = 3600L
private val radarTimestamp = DateTimeFormatter.ofPattern("uuuuMMddHHmmss", Locale.ROOT)
    .withResolverStyle(ResolverStyle.STRICT)

internal data class RadarFrame(
    val base: String, val valid: String, val baseTime: Instant, val validTime: Instant,
    val member: String,
)

internal fun radarFrames(entries: JSONArray, element: String): List<RadarFrame> =
    (0 until entries.length()).mapNotNull { index ->
        val item = entries.optJSONObject(index) ?: return@mapNotNull null
        val elements = item.optJSONArray("elements") ?: return@mapNotNull null
        if ((0 until elements.length()).none { elements.optString(it) == element }) return@mapNotNull null
        val base = item.optString("basetime")
        val valid = item.optString("validtime")
        fun time(value: String) = runCatching {
            require(value.length == 14)
            LocalDateTime.parse(value, radarTimestamp).toInstant(ZoneOffset.UTC)
        }.getOrNull()
        RadarFrame(base, valid, time(base) ?: return@mapNotNull null, time(valid) ?: return@mapNotNull null,
            item.optString("member", if (element == "rasrf") "" else "none"))
    }

// Web の radar-forecast.js と同じ初期時刻・リードタイムの選び方。
internal fun selectForecastFrames(frames: List<RadarFrame>, cutoff: Instant): List<RadarFrame> {
    val byTime = mutableMapOf<Instant, RadarFrame>()
    val nearByLead = mutableMapOf<Long, RadarFrame>()
    val newestFirst = frames.sortedWith(compareByDescending<RadarFrame> { it.baseTime }
        .thenByDescending { it.member == "immed" })
    for (frame in newestFirst) {
        val seconds = frame.validTime.epochSecond - frame.baseTime.epochSecond
        if (seconds % HOUR_SECONDS != 0L || frame.baseTime > cutoff || frame.validTime <= cutoff) continue
        val lead = seconds / HOUR_SECONDS
        val short = lead in 1L..6L && (frame.member == "immed" || frame.member == "none")
        val long = lead in 7L..15L && frame.member == "none" && frame.baseTime.epochSecond % HOUR_SECONDS == 0L
        if (short || long) byTime.putIfAbsent(frame.validTime, frame)
        if (short) nearByLead.putIfAbsent(lead, frame)
    }
    val candidates = byTime.values.sortedBy { it.validTime }
    val near = nearByLead.values.map { it.validTime }.distinct().sorted()
    val far = candidates.map { it.validTime }.filter { it > (near.lastOrNull() ?: cutoff) }
    return buildList {
        var previous = cutoff
        for (valid in near + far) {
            while (valid > previous.plusSeconds(HOUR_SECONDS)) {
                val between = candidates.filter { it.validTime > previous && it.validTime < valid }
                val bridge = between.findLast { it.validTime <= previous.plusSeconds(HOUR_SECONDS) }
                    ?: between.firstOrNull() ?: break
                add(bridge)
                previous = bridge.validTime
            }
            add(byTime.getValue(valid))
            previous = valid
        }
    }
}

internal fun miniRadarForecast(frames: List<RadarFrame>, observed: Instant, cutoff: Instant): List<RadarFrame> =
    closestPanels(selectForecastFrames(frames, cutoff), observed)

private fun closestPanels(frames: List<RadarFrame>, observed: Instant): List<RadarFrame> {
    // 短時間予報は前1時間の雨量。目標時刻を含む区間を優先する。
    val panels = listOf(1L, 3L).mapNotNull { hour ->
        val target = observed.plusSeconds(hour * HOUR_SECONDS)
        fun distance(frame: RadarFrame) = abs(frame.validTime.epochSecond - target.epochSecond)
        frames.firstOrNull { target > it.validTime.minusSeconds(HOUR_SECONDS) && target <= it.validTime }
            ?: frames.minByOrNull(::distance)?.takeIf { distance(it) <= HOUR_SECONDS }
    }
    return panels.takeIf { it.size == 2 && it[0].validTime < it[1].validTime }.orEmpty()
}

internal fun useMiniRadar(width: Float, height: Float) = width >= 220 && height >= 105

internal fun miniRadarPanelLabels(current: RadarFrame, forecasts: List<RadarFrame>): List<String> {
    val now = current.validTime.atZone(japanZone)
    val currentLabel = "今 ${now.hour}:${String.format(Locale.ROOT, "%02d", now.minute)}"
    return listOf(currentLabel) + forecasts.mapIndexed { index, frame ->
        val start = frame.validTime.minusSeconds(HOUR_SECONDS).atZone(japanZone)
        val hours = if (index == 0) 1 else 3
        // 10分ごとの予報では区間が 13:50〜14:50 のようになるため、「13時台」と丸めない。
        val period = if (start.minute == 0) "${start.hour}時台"
            else "${start.hour}:${String.format(Locale.ROOT, "%02d", start.minute)}〜"
        "${hours}時間後 $period"
    }
}

internal val miniRadarLegendSteps = listOf(
    "1" to 0xFFA0D2FF.toInt(),
    "5" to 0xFF218CFF.toInt(),
    "20" to 0xFFFAF500.toInt(),
    "50+" to 0xFFFF2800.toInt(),
)

internal fun blendRadarLegendColor(color: Int, alpha: Int = 172, base: Int = 0xFFF5F5F5.toInt()): Int {
    val inv = 255 - alpha
    val r = (((color ushr 16) and 0xFF) * alpha + ((base ushr 16) and 0xFF) * inv + 127) / 255
    val g = (((color ushr 8) and 0xFF) * alpha + ((base ushr 8) and 0xFF) * inv + 127) / 255
    val b = ((color and 0xFF) * alpha + (base and 0xFF) * inv + 127) / 255
    return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
}
