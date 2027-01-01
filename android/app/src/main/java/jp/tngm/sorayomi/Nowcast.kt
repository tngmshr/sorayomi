package jp.tngm.sorayomi

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URL
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale
import javax.net.ssl.HttpsURLConnection
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.tan

internal const val NOWCAST_ZOOM = 10
internal const val NOWCAST_TILE_SIZE = 256
internal const val NOWCAST_THRESHOLD_MM = 1
internal const val NOWCAST_MAX_AGE_MS = 20L * 60_000L
internal const val NOWCAST_MAX_HORIZON_MS = 60L * 60_000L
internal const val NOWCAST_REFRESH_INTERVAL_MS = 5L * 60_000L

internal data class NowcastLevel(
    val level: Int,
    val minMm: Int,
    val label: String,
    val rgb: Int?,
)

internal val NOWCAST_LEVELS: List<NowcastLevel> = listOf(
    NowcastLevel(0, 0, "降水なし", null),
    NowcastLevel(1, 0, "0〜1mm/h未満", 0xF2F2FF),
    NowcastLevel(2, 1, "1〜5mm/h", 0xA0D2FF),
    NowcastLevel(3, 5, "5〜10mm/h", 0x218CFF),
    NowcastLevel(4, 10, "10〜20mm/h", 0x0041FF),
    NowcastLevel(5, 20, "20〜30mm/h", 0xFAF500),
    NowcastLevel(6, 30, "30〜50mm/h", 0xFF9900),
    NowcastLevel(7, 50, "50〜80mm/h", 0xFF2800),
    NowcastLevel(8, 80, "80mm/h以上", 0xB40068),
)

private val NOWCAST_COLOR_MAP: Map<Int, NowcastLevel> = NOWCAST_LEVELS
    .drop(1)
    .associateBy { requireNotNull(it.rgb) }

private val nowcastClockFormatter: DateTimeFormatter =
    DateTimeFormatter.ofPattern("HH:mm", Locale.JAPAN).withZone(japanZone)

internal data class NowcastTileCoord(val z: Int, val x: Int, val y: Int, val px: Int, val py: Int)

internal enum class NowcastKind { START, STOP, NONE, CONTINUES, UNKNOWN, OUTSIDE }

internal data class NowcastSample(
    val baseMs: Long,
    val validMs: Long,
    val level: NowcastLevel?,
)

internal data class NowcastOutlook(
    val kind: NowcastKind,
    val basetimeMs: Long? = null,
    val targetTimeMs: Long? = null,
    val untilTimeMs: Long? = null,
)

internal data class NowcastCache(
    val placeKey: String,
    val basetimeMs: Long,
    val samples: List<NowcastSample>,
)

internal data class WeatherNotice(val title: String, val body: String)

internal fun classifyNowcastPixel(r: Int, g: Int, b: Int, a: Int): NowcastLevel? {
    if (r !in 0..255 || g !in 0..255 || b !in 0..255 || a !in 0..255) return null
    if (a == 0) return NOWCAST_LEVELS[0]
    if (a != 255) return null
    return NOWCAST_COLOR_MAP[(r shl 16) or (g shl 8) or b]
}

internal fun classifyNowcastArgb(argb: Int): NowcastLevel? = classifyNowcastPixel(
    r = (argb ushr 16) and 0xFF,
    g = (argb ushr 8) and 0xFF,
    b = argb and 0xFF,
    a = (argb ushr 24) and 0xFF,
)

internal fun latLonToNowcastTile(lat: Double, lon: Double): NowcastTileCoord? {
    if (!lat.isFinite() || !lon.isFinite() || abs(lat) > 85.05112878 || abs(lon) > 180.0) {
        return null
    }
    val n = 1 shl NOWCAST_ZOOM
    val xFloat = ((lon + 180.0) / 360.0) * n
    val latRad = lat * PI / 180.0
    val yFloat = ((1.0 - ln(tan(latRad) + 1.0 / cos(latRad)) / PI) / 2.0) * n
    val x = floor(xFloat).toInt().coerceIn(0, n - 1)
    val y = floor(yFloat).toInt().coerceIn(0, n - 1)
    val px = floor((xFloat - x) * NOWCAST_TILE_SIZE).toInt().coerceIn(0, NOWCAST_TILE_SIZE - 1)
    val py = floor((yFloat - y) * NOWCAST_TILE_SIZE).toInt().coerceIn(0, NOWCAST_TILE_SIZE - 1)
    return NowcastTileCoord(NOWCAST_ZOOM, x, y, px, py)
}

internal fun isNowcastSupported(place: WeatherPlace): Boolean =
    WidgetRadar.supported(place) && (place.office != null || place.class10 != null || place.code != null)

private fun deduplicateNowcastFrames(frames: List<RadarFrame>): List<RadarFrame> {
    val byValid = LinkedHashMap<Long, RadarFrame>()
    for (frame in frames) {
        val validMs = frame.validTime.toEpochMilli()
        val existing = byValid[validMs]
        if (existing == null || frame.baseTime > existing.baseTime) {
            byValid[validMs] = frame
        }
    }
    return byValid.values.sortedBy { it.validTime }
}

internal fun selectNowcastPointFrames(n1: List<RadarFrame>, n2: List<RadarFrame>): List<RadarFrame> {
    val latestN1 = deduplicateNowcastFrames(n1).lastOrNull()
    val validN2 = deduplicateNowcastFrames(n2).filter { frame ->
        val lead = frame.validTime.toEpochMilli() - frame.baseTime.toEpochMilli()
        lead in 0L..NOWCAST_MAX_HORIZON_MS
    }
    val combined = deduplicateNowcastFrames(listOfNotNull(latestN1) + validN2)
    return if (latestN1 != null) combined.filter { it.validTime >= latestN1.validTime } else combined
}

internal fun evaluateNowcastOutlook(
    frames: List<RadarFrame>,
    levels: List<NowcastLevel?>,
    nowMs: Long,
): NowcastOutlook {
    if (frames.isEmpty() || frames.size != levels.size) return NowcastOutlook(NowcastKind.UNKNOWN)
    val samples = frames.mapIndexed { index, frame ->
        NowcastSample(frame.baseTime.toEpochMilli(), frame.validTime.toEpochMilli(), levels[index])
    }
    return evaluateNowcastSamples(samples, nowMs)
}

internal fun evaluateNowcastSamples(samples: List<NowcastSample>, nowMs: Long): NowcastOutlook {
    if (samples.isEmpty()) return NowcastOutlook(NowcastKind.UNKNOWN)
    val byValid = LinkedHashMap<Long, NowcastSample>()
    var latestBase = Long.MIN_VALUE
    for (sample in samples) {
        if (sample.baseMs > latestBase) latestBase = sample.baseMs
        val existing = byValid[sample.validMs]
        if (existing == null || sample.baseMs >= existing.baseMs) {
            byValid[sample.validMs] = sample
        }
    }
    if (latestBase == Long.MIN_VALUE || nowMs - latestBase > NOWCAST_MAX_AGE_MS) {
        return NowcastOutlook(NowcastKind.UNKNOWN)
    }
    val entries = byValid.values.sortedBy { it.validMs }
    var current: NowcastSample? = null
    for (entry in entries) {
        if (entry.validMs <= nowMs) current = entry else break
    }
    if (current == null) return NowcastOutlook(NowcastKind.UNKNOWN)
    val future = entries.filter {
        it.validMs > nowMs &&
            it.validMs <= nowMs + NOWCAST_MAX_HORIZON_MS &&
            it.validMs - it.baseMs <= NOWCAST_MAX_HORIZON_MS
    }
    if (future.isEmpty()) return NowcastOutlook(NowcastKind.UNKNOWN)
    val timeline = listOf(current) + future
    if (timeline.any { it.level == null }) return NowcastOutlook(NowcastKind.UNKNOWN)
    val basetimeMs = timeline.maxOf { it.baseMs }
    val isWet: (NowcastLevel) -> Boolean = { it.minMm >= NOWCAST_THRESHOLD_MM }
    val currentLevel = checkNotNull(current.level)
    return if (!isWet(currentLevel)) {
        val hit = future.firstOrNull { isWet(checkNotNull(it.level)) }
        if (hit != null) {
            NowcastOutlook(NowcastKind.START, basetimeMs = basetimeMs, targetTimeMs = hit.validMs)
        } else {
            NowcastOutlook(NowcastKind.NONE, basetimeMs = basetimeMs, untilTimeMs = future.last().validMs)
        }
    } else {
        val hit = future.firstOrNull { !isWet(checkNotNull(it.level)) }
        if (hit != null) {
            NowcastOutlook(NowcastKind.STOP, basetimeMs = basetimeMs, targetTimeMs = hit.validMs)
        } else {
            NowcastOutlook(NowcastKind.CONTINUES, basetimeMs = basetimeMs, untilTimeMs = future.last().validMs)
        }
    }
}

internal fun formatNowcastTime(epochMs: Long): String =
    nowcastClockFormatter.format(Instant.ofEpochMilli(epochMs))

internal fun nowcastRainNotification(placeName: String, outlook: NowcastOutlook): WeatherNotice? {
    if (outlook.kind != NowcastKind.START) return null
    val baseMs = outlook.basetimeMs ?: return null
    val targetMs = outlook.targetTimeMs ?: return null
    val target = formatNowcastTime(targetMs)
    val issued = formatNowcastTime(baseMs)
    return WeatherNotice(
        title = "${placeName}: ${target}に雨や雪の予測",
        body = "気象庁 降水ナウキャスト（${issued}発表）で、${target}に1mm/h以上の予測です。",
    )
}

internal fun formatNowcastWidgetSummary(outlook: NowcastOutlook?, maxPop3h: Int?): String {
    when (outlook?.kind) {
        NowcastKind.START -> outlook.targetTimeMs?.let {
            return "${formatNowcastTime(it)}に1mm/h以上の予測"
        }
        NowcastKind.STOP -> outlook.targetTimeMs?.let {
            return "${formatNowcastTime(it)}に1mm/h未満の予測"
        }
        NowcastKind.NONE -> outlook.untilTimeMs?.let {
            return "${formatNowcastTime(it)}まで1mm/h以上の予測なし"
        }
        NowcastKind.CONTINUES -> outlook.untilTimeMs?.let {
            return "${formatNowcastTime(it)}まで1mm/h以上が続く予測"
        }
        NowcastKind.UNKNOWN, NowcastKind.OUTSIDE, null -> Unit
    }
    return if (maxPop3h != null && maxPop3h in 0..100) {
        "3時間の降水確率 最大${maxPop3h}%"
    } else {
        "降水データなし"
    }
}

internal fun encodeNowcastCache(cache: NowcastCache): String {
    val frames = JSONArray()
    for (sample in cache.samples) {
        frames.put(
            JSONObject()
                .put("base", sample.baseMs)
                .put("valid", sample.validMs)
                .put("level", sample.level?.level ?: JSONObject.NULL),
        )
    }
    return JSONObject()
        .put("placeKey", cache.placeKey)
        .put("basetime", cache.basetimeMs)
        .put("frames", frames)
        .toString()
}

internal fun decodeNowcastCache(raw: String?): NowcastCache? {
    if (raw.isNullOrBlank()) return null
    return runCatching {
        val json = JSONObject(raw)
        val placeKey = json.optString("placeKey").takeIf { it.isNotEmpty() } ?: return null
        if (!json.has("basetime") || json.isNull("basetime")) return null
        val basetimeMs = json.getLong("basetime")
        val array = json.optJSONArray("frames") ?: return null
        val samples = buildList(array.length()) {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: return null
                if (!item.has("base") || item.isNull("base") || !item.has("valid") || item.isNull("valid")) return null
                val baseMs = item.getLong("base")
                val validMs = item.getLong("valid")
                val level = if (item.isNull("level")) {
                    null
                } else {
                    val code = item.optInt("level", -1)
                    NOWCAST_LEVELS.getOrNull(code)
                }
                add(NowcastSample(baseMs, validMs, level))
            }
        }
        NowcastCache(placeKey, basetimeMs, samples)
    }.getOrNull()
}

internal fun evaluateNowcastCache(
    cache: NowcastCache?,
    expectedPlaceKey: String,
    nowMs: Long,
): NowcastOutlook {
    if (cache == null || cache.placeKey != expectedPlaceKey || nowMs - cache.basetimeMs > NOWCAST_MAX_AGE_MS) {
        return NowcastOutlook(NowcastKind.UNKNOWN)
    }
    return evaluateNowcastSamples(cache.samples, nowMs)
}

internal object NowcastClient {
    private const val NOWCAST_BASE = "https://www.jma.go.jp/bosai/jmatile/data/nowc"
    private const val MAX_TILE_BYTES = 512 * 1024

    fun fetch(place: WeatherPlace, prefetchedN1: JSONArray? = null): NowcastCache? {
        if (!isNowcastSupported(place)) return null
        val tile = latLonToNowcastTile(place.lat, place.lon) ?: return null
        return runCatching {
            val n1Json = prefetchedN1 ?: JSONArray(WeatherData.get("$NOWCAST_BASE/targetTimes_N1.json"))
            val n2Json = JSONArray(WeatherData.get("$NOWCAST_BASE/targetTimes_N2.json"))
            val frames = selectNowcastPointFrames(
                radarFrames(n1Json, "hrpns"),
                radarFrames(n2Json, "hrpns"),
            )
            if (frames.isEmpty()) return null
            var failed = false
            val samples = frames.map { frame ->
                val level = if (failed) {
                    null
                } else {
                    val url = "$NOWCAST_BASE/${frame.base}/none/${frame.valid}/surf/hrpns/$NOWCAST_ZOOM/${tile.x}/${tile.y}.png"
                    readTilePixel(url, tile.px, tile.py).also { if (it == null) failed = true }
                }
                NowcastSample(frame.baseTime.toEpochMilli(), frame.validTime.toEpochMilli(), level)
            }
            val basetimeMs = samples.maxOf { it.baseMs }
            NowcastCache(place.key, basetimeMs, samples)
        }.getOrNull()
    }

    private fun readTilePixel(url: String, px: Int, py: Int): NowcastLevel? {
        val connection = URL(url).openConnection() as HttpsURLConnection
        return try {
            connection.connectTimeout = 4_000
            connection.readTimeout = 4_000
            connection.instanceFollowRedirects = false
            // 404 を含む HTTP 200 以外は不明扱い（透明＝降水なしと誤認しない）
            if (connection.responseCode != 200) return null
            val bytes = connection.inputStream.use { stream ->
                val buffer = ByteArray(8192)
                val out = ByteArrayOutputStream()
                var total = 0
                while (true) {
                    val read = stream.read(buffer)
                    if (read <= 0) break
                    total += read
                    if (total > MAX_TILE_BYTES) throw IOException("画像タイルが大きすぎます")
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth != NOWCAST_TILE_SIZE || bounds.outHeight != NOWCAST_TILE_SIZE) return null
            val decodeOptions = BitmapFactory.Options().apply {
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inPremultiplied = false
            }
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions) ?: return null
            try {
                val pixel = IntArray(1)
                bitmap.getPixels(pixel, 0, 1, px, py, 1, 1)
                classifyNowcastArgb(pixel[0])
            } finally {
                bitmap.recycle()
            }
        } catch (_: Exception) {
            null
        } finally {
            connection.disconnect()
        }
    }
}
