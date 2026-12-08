package jp.tngm.sorayomi

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.util.AtomicFile
import android.util.LruCache
import org.json.JSONArray
import java.io.BufferedInputStream
import java.io.File
import java.io.IOException
import java.net.URL
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import kotlin.math.PI
import kotlin.math.asinh
import kotlin.math.roundToInt
import kotlin.math.tan

internal object WidgetRadar {
    private const val ZOOM = 10
    private const val TILE = 256
    private const val IMAGE = 256
    private const val NOWCAST = "https://www.jma.go.jp/bosai/jmatile/data/nowc"
    private const val RASRF = "https://www.jma.go.jp/bosai/jmatile/data/rasrf"
    private const val PALE = "https://cyberjapandata.gsi.go.jp/xyz/pale"
    private val displayTime = DateTimeFormatter.ofPattern("M/d HH:mm", Locale.JAPAN).withZone(japanZone)
    private val clock = DateTimeFormatter.ofPattern("HH:mm", Locale.JAPAN).withZone(japanZone)
    private val maps = LruCache<String, Bitmap>(8)
    private val imageLock = Any()

    data class Cached(val current: Bitmap?, val strip: Bitmap?, val at: Long, val failed: Boolean, val stripFailed: Boolean)

    fun supported(place: WeatherPlace) = place.lat in 20.0..48.0 && place.lon in 122.0..155.0

    fun cached(context: Context, place: WeatherPlace, withStrip: Boolean): Cached = synchronized(imageLock) {
        val prefs = prefs(context)
        val at = prefs.getLong(place.key, 0)
        val failed = prefs.getBoolean("${place.key}:failed", false)
        val stripFailed = prefs.getBoolean("${place.key}:stripFailed", false)
        val strip = if (withStrip && !failed && !stripFailed && at > 0 && prefs.getLong("${place.key}:stripAt", 0) == at)
            readImage(file(context, place, strip = true)) else null
        val current = readImage(file(context, place))
        Cached(current, strip, if (current != null && prefs.contains("${place.key}:observed")) at else 0L, failed, stripFailed)
    }

    fun needsStrip(context: Context, place: WeatherPlace): Boolean = synchronized(imageLock) {
        val prefs = prefs(context)
        val at = prefs.getLong(place.key, 0)
        supported(place) && (at == 0L || prefs.getLong("${place.key}:stripAt", 0) != at ||
            prefs.getBoolean("${place.key}:stripFailed", false) || !file(context, place, strip = true).baseFile.isFile)
    }

    private fun readImage(file: AtomicFile): Bitmap? =
        runCatching { file.openRead().use { BitmapFactory.decodeStream(it) } }.getOrNull()

    fun creditIntent(context: Context): PendingIntent = PendingIntent.getActivity(context, 0,
        Intent(Intent.ACTION_VIEW, Uri.parse("https://maps.gsi.go.jp/development/ichiran.html")),
        PendingIntent.FLAG_IMMUTABLE)

    // false は通信や取得に失敗した場合。制限中・対象外は再試行不要。
    @Synchronized
    fun refresh(context: Context, place: WeatherPlace, force: Boolean, withStrip: Boolean, online: Boolean): Boolean {
        if (!supported(place)) return true
        val prefs = prefs(context)
        val key = place.key
        val now = System.currentTimeMillis()
        val at = prefs.getLong(key, 0)
        val refreshCurrent = shouldRefreshRadar(now, at, force, prefs.getBoolean("$key:failed", false),
            prefs.contains("$key:observed") && file(context, place).baseFile.isFile)
        val refreshStrip = withStrip && (refreshCurrent || needsStrip(context, place))
        if (!refreshCurrent && !refreshStrip) return true

        val current = runCatching {
            if (!online) throw IOException("通信できません")
            val frame = radarFrames(JSONArray(WeatherData.get("$NOWCAST/targetTimes_N1.json")), "hrpns")
                .filter { it.baseTime == it.validTime }.maxByOrNull { it.validTime }
                ?: throw IOException("雨雲の観測時刻がありません")
            if (now - frame.validTime.toEpochMilli() !in -widgetRadarRefreshInterval..TimeUnit.HOURS.toMillis(2)) {
                throw IOException("雨雲の観測時刻が有効範囲外です")
            }
            val image = draw(place, frame, forecast = false)
            val saved = System.currentTimeMillis()
            synchronized(imageLock) {
                writeImage(file(context, place), label(image.copy(Bitmap.Config.ARGB_8888, true), frame))
                prefs.edit().putLong(key, saved).putLong("$key:observed", frame.validTime.toEpochMilli())
                    .putBoolean("$key:failed", false).apply()
            }
            Triple(frame, image, saved)
        }.getOrElse {
            prefs.edit().putBoolean("$key:failed", true).apply()
            return false
        }
        if (!refreshStrip) return true

        return runCatching {
            val (frame, image, saved) = current
            val cutoff = radarFrames(JSONArray(WeatherData.get("$NOWCAST/targetTimes_N2.json")), "hrpns")
                .filter { it.validTime > frame.validTime }.maxOfOrNull { it.validTime } ?: frame.validTime
            val list = radarFrames(JSONArray(WeatherData.get("$RASRF/targetTimes.json")), "rasrf")
            val forecasts = miniRadarForecast(list, frame.validTime, cutoff)
            if (forecasts.size != 2) throw IOException("雨雲の予報コマがありません")
            val strip = strip(place, frame, image, forecasts)
            synchronized(imageLock) {
                writeImage(file(context, place, strip = true), strip)
                prefs.edit().putLong("$key:stripAt", saved).putBoolean("$key:stripFailed", false).apply()
            }
        }.onFailure { prefs.edit().putBoolean("$key:stripFailed", true).apply() }.isSuccess
    }

    private fun prefs(context: Context) = context.getSharedPreferences("widget_radar", Context.MODE_PRIVATE)

    private fun file(context: Context, place: WeatherPlace, strip: Boolean = false): AtomicFile {
        val suffix = if (strip) "_strip" else ""
        return AtomicFile(File(context.cacheDir, "weather-maps/${place.lat}_${place.lon}$suffix.png"))
    }

    private fun writeImage(file: AtomicFile, image: Bitmap) {
        val output = file.startWrite()
        try {
            if (!image.compress(Bitmap.CompressFormat.PNG, 100, output)) throw IOException("雨雲画像の保存失敗")
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
    }

    private fun draw(place: WeatherPlace, frame: RadarFrame, forecast: Boolean): Bitmap {
        val world = TILE * (1 shl ZOOM)
        val centerX = ((place.lon + 180) / 360 * world).roundToInt()
        val centerY = ((1 - asinh(tan(place.lat * PI / 180)) / PI) / 2 * world).roundToInt()
        val originX = centerX - IMAGE / 2
        val originY = centerY - IMAGE / 2
        val bitmap = Bitmap.createBitmap(IMAGE, IMAGE, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        for (y in originY / TILE..(originY + IMAGE - 1) / TILE) {
            for (x in originX / TILE..(originX + IMAGE - 1) / TILE) {
                val path = "$ZOOM/$x/$y.png"
                val dx = (x * TILE - originX).toFloat()
                val dy = (y * TILE - originY).toFloat()
                val map = maps.get(path) ?: (tile("$PALE/$path") ?: throw IOException("淡色地図がありません"))
                    .also { maps.put(path, it) }
                paint.alpha = 255
                canvas.drawBitmap(map, dx, dy, paint)
                val source = if (forecast) "$RASRF/${frame.base}/${frame.member}/${frame.valid}/surf/rasrf" else
                    "$NOWCAST/${frame.base}/none/${frame.valid}/surf/hrpns"
                val rain = tile("$source/$path", missingIsClear = !forecast)
                if (rain != null) {
                    paint.alpha = 172
                    canvas.drawBitmap(rain, dx, dy, paint)
                }
            }
        }

        val middle = IMAGE / 2f
        paint.alpha = 255
        paint.color = Color.WHITE
        canvas.drawCircle(middle, middle, 8f, paint)
        paint.color = Color.rgb(63, 81, 216)
        canvas.drawCircle(middle, middle, 5.3f, paint)

        return bitmap
    }

    private fun strip(place: WeatherPlace, current: RadarFrame, image: Bitmap, forecasts: List<RadarFrame>): Bitmap {
        // 3 コマを1枚にまとめる。ARGB_8888 でも約 192 KiB。
        val panel = 136
        val totalWidth = panel * 3
        val result = Bitmap.createBitmap(totalWidth, 120, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val captions = miniRadarPanelLabels(current, forecasts)
        paint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        for (index in captions.indices) {
            val frameImage = if (index == 0) image else draw(place, forecasts[index - 1], forecast = true)
            val left = index * panel
            paint.color = Color.rgb(35, 43, 85)
            canvas.drawRoundRect(left.toFloat(), 0f, (left + panel - 3).toFloat(), 101f, 4f, 4f, paint)
            val center = frameImage.width / 2
            val source = android.graphics.Rect(center - 78, center - 58, center + 78, center + 42)
            val dest = android.graphics.Rect(left + 1, 19, left + panel - 4, 99)
            canvas.drawBitmap(frameImage, source, dest, paint)
            if (index != 0) frameImage.recycle()
            paint.color = Color.WHITE
            paint.textAlign = Paint.Align.CENTER
            paint.textSize = 13.5f
            canvas.drawText(captions[index], left + panel / 2f, 14f, paint)
        }
        paint.color = Color.rgb(35, 43, 85)
        canvas.drawRoundRect(0f, 102f, (totalWidth - 3).toFloat(), 120f, 4f, 4f, paint)
        paint.textAlign = Paint.Align.LEFT
        paint.textSize = 11f
        val weak = "弱"
        val strong = "強 (mm/h)"
        val swatchW = 16f
        val swatchH = 9f
        val gap = 5f
        val legendWidth = paint.measureText(weak) + gap +
            miniRadarLegendSteps.sumOf { (label, _) -> (swatchW + 3f + paint.measureText(label) + gap).toDouble() }.toFloat() +
            paint.measureText(strong)
        var cursorX = (totalWidth - 3f - legendWidth) / 2f
        val baseline = 115f
        paint.color = Color.WHITE
        canvas.drawText(weak, cursorX, baseline, paint)
        cursorX += paint.measureText(weak) + gap
        for ((label, rawColor) in miniRadarLegendSteps) {
            paint.color = blendRadarLegendColor(rawColor)
            canvas.drawRect(cursorX, baseline - swatchH, cursorX + swatchW, baseline, paint)
            cursorX += swatchW + 3f
            paint.color = Color.WHITE
            canvas.drawText(label, cursorX, baseline, paint)
            cursorX += paint.measureText(label) + gap
        }
        canvas.drawText(strong, cursorX, baseline, paint)
        return result
    }

    private fun label(bitmap: Bitmap, frame: RadarFrame): Bitmap {
        val canvas = Canvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val label = displayTime.format(frame.validTime)
        paint.textSize = 19f
        paint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        val textWidth = paint.measureText(label)
        paint.color = Color.rgb(35, 43, 85)
        canvas.drawRoundRect(6f, 6f, 22f + textWidth, 34f, 6f, 6f, paint)
        paint.color = Color.WHITE
        canvas.drawText(label, 14f, 26f, paint)
        return bitmap
    }

    private fun tile(url: String, missingIsClear: Boolean = false): Bitmap? {
        val connection = URL(url).openConnection() as HttpsURLConnection
        return try {
            connection.connectTimeout = 4_000
            connection.readTimeout = 4_000
            connection.instanceFollowRedirects = false
            when (val status = connection.responseCode) {
                200 -> BufferedInputStream(connection.inputStream).use { stream ->
                    stream.mark(64 * 1024)
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeStream(stream, null, bounds)
                    if (bounds.outWidth != TILE || bounds.outHeight != TILE) throw IOException("画像タイルのサイズが不正です")
                    stream.reset()
                    BitmapFactory.decodeStream(stream) ?: throw IOException("画像タイルを読み込めません")
                }
                // 雨雲が描かれていないタイルは、配信元に PNG がないことがある。
                404 -> if (missingIsClear) null else throw IOException("地図タイルがありません")
                else -> throw IOException("HTTP $status")
            }
        } finally {
            connection.disconnect()
        }
    }
}
