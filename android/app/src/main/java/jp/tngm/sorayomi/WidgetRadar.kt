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
import java.io.File
import java.io.IOException
import java.net.URL
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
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
    private const val PALE = "https://cyberjapandata.gsi.go.jp/xyz/pale"
    private val period = TimeUnit.MINUTES.toMillis(30)
    private val latestFrameLifetime = TimeUnit.MINUTES.toMillis(2)
    private val timestamp = DateTimeFormatter.ofPattern("uuuuMMddHHmmss", Locale.JAPAN)
    private val displayTime = DateTimeFormatter.ofPattern("M/d HH:mm", Locale.JAPAN).withZone(ZoneId.of("Asia/Tokyo"))
    private val maps = LruCache<String, Bitmap>(16)
    private val imageLock = Any()
    private var recentFrame: Frame? = null
    private var frameFetchedAt = 0L

    private data class Frame(val base: String, val valid: String)

    fun cached(context: Context, place: WeatherPlace): Bitmap? = synchronized(imageLock) {
        runCatching { file(context, place).openRead().use { BitmapFactory.decodeStream(it) } }.getOrNull()
    }

    fun creditIntent(context: Context): PendingIntent = PendingIntent.getActivity(context, 0,
        Intent(Intent.ACTION_VIEW, Uri.parse("https://maps.gsi.go.jp/development/ichiran.html")),
        PendingIntent.FLAG_IMMUTABLE)

    @Synchronized
    fun refresh(context: Context, place: WeatherPlace): Boolean {
        if (place.lat !in 20.0..48.0 || place.lon !in 122.0..155.0) return false
        val prefs = context.getSharedPreferences("widget_radar", Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (now - prefs.getLong(place.key, 0) in 0 until period) return false
        prefs.edit().putLong(place.key, now).apply()
        return runCatching {
            val frame = frame(now)
            val image = draw(place, frame)
            synchronized(imageLock) {
                val target = file(context, place)
                val output = target.startWrite()
                try {
                    if (!image.compress(Bitmap.CompressFormat.PNG, 100, output)) throw IOException("雨雲画像の保存失敗")
                    target.finishWrite(output)
                } catch (error: Exception) {
                    target.failWrite(output)
                    throw error
                }
            }
        }.isSuccess
    }

    private fun file(context: Context, place: WeatherPlace): AtomicFile =
        AtomicFile(File(context.cacheDir, "weather-maps/${place.lat}_${place.lon}.png"))

    private fun frame(now: Long): Frame {
        if (now - frameFetchedAt in 0 until latestFrameLifetime) recentFrame?.let { return it }
        val frames = JSONArray(WeatherData.get("$NOWCAST/targetTimes_N1.json"))
        val latest = (0 until frames.length()).mapNotNull { index ->
            val item = frames.optJSONObject(index) ?: return@mapNotNull null
            val elements = item.optJSONArray("elements") ?: return@mapNotNull null
            val base = item.optString("basetime")
            val valid = item.optString("validtime")
            if (base.length == 14 && base.all(Char::isDigit) && valid == base &&
                (0 until elements.length()).any { elements.optString(it) == "hrpns" }) Frame(base, valid) else null
        }.maxByOrNull { it.valid } ?: throw IOException("雨雲の観測時刻がありません")
        recentFrame = latest
        frameFetchedAt = now
        return latest
    }

    private fun draw(place: WeatherPlace, frame: Frame): Bitmap {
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
                val rain = tile("$NOWCAST/${frame.base}/none/${frame.valid}/surf/hrpns/$path", missingIsClear = true)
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

        val time = LocalDateTime.parse(frame.valid, timestamp).toInstant(ZoneOffset.UTC)
        val label = displayTime.format(time)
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
                200 -> connection.inputStream.use { BitmapFactory.decodeStream(it) }
                    ?.takeIf { it.width == TILE && it.height == TILE } ?: throw IOException("画像タイルを読み込めません")
                // 雨雲が描かれていないタイルは、配信元に PNG がないことがある。
                404 -> if (missingIsClear) null else throw IOException("地図タイルがありません")
                else -> throw IOException("HTTP $status")
            }
        } finally {
            connection.disconnect()
        }
    }
}
