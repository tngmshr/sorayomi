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
            item.optString("member", "none"))
    }

// Web の radar-forecast.js と同じ初期時刻・リードタイムの選び方。
internal fun selectForecastFrames(frames: List<RadarFrame>, cutoff: Instant): List<RadarFrame> {
    val eligible = frames.filter { frame ->
        val lead = frame.validTime.epochSecond - frame.baseTime.epochSecond
        frame.member == "none" && frame.baseTime <= cutoff && lead % HOUR_SECONDS == 0L && lead / HOUR_SECONDS in 1L..15L
    }
    fun select(group: List<RadarFrame>, first: Long, last: Long, after: Instant): List<RadarFrame> {
        val base = group.maxOfOrNull { it.baseTime } ?: return emptyList()
        return group.filter {
            val lead = it.validTime.epochSecond - base.epochSecond
            it.validTime > after && lead % HOUR_SECONDS == 0L && lead / HOUR_SECONDS in first..last
        }.sortedByDescending { it.baseTime }.distinctBy { it.validTime }.sortedBy { it.validTime }
    }
    val short = eligible.filter { it.validTime.epochSecond - it.baseTime.epochSecond <= 6 * HOUR_SECONDS }
    val long = eligible.filter {
        it.validTime.epochSecond - it.baseTime.epochSecond >= 7 * HOUR_SECONDS &&
            it.baseTime.epochSecond % HOUR_SECONDS == 0L
    }
    val near = select(short, 2, 6, cutoff)
    return near + select(long, 7, 15, near.lastOrNull()?.validTime ?: cutoff)
}

internal fun miniRadarForecast(frames: List<RadarFrame>, observed: Instant, cutoff: Instant): List<RadarFrame> {
    val regular = selectForecastFrames(frames, cutoff)
    // 通常版で2コマ揃わない時は、気象庁が同じ一覧で配信する速報版を使う。
    val immediate = frames.filter {
        val lead = it.validTime.epochSecond - it.baseTime.epochSecond
        it.member == "immed" && it.baseTime <= cutoff && it.validTime > cutoff &&
            lead % HOUR_SECONDS == 0L && lead / HOUR_SECONDS in 1L..6L
    }
    val latestBase = immediate.maxOfOrNull { it.baseTime }
    return closestPanels(regular, observed).ifEmpty {
        closestPanels(immediate.filter { it.baseTime == latestBase }, observed)
    }
}

private fun closestPanels(frames: List<RadarFrame>, observed: Instant): List<RadarFrame> {
    // 短時間予報は前1時間の雨量。対象時刻に近い区間を選び、画像には実際の時間帯を表示する。
    val panels = listOf(1L, 3L).mapNotNull { hour ->
        val target = observed.plusSeconds(hour * HOUR_SECONDS)
        fun distance(frame: RadarFrame) = abs(frame.validTime.epochSecond - target.epochSecond)
        frames.minByOrNull(::distance)?.takeIf { distance(it) <= HOUR_SECONDS }
    }
    return panels.takeIf { it.size == 2 && it[0].validTime < it[1].validTime }.orEmpty()
}

internal fun useMiniRadar(width: Float, height: Float) = width >= 220 && height >= 105
