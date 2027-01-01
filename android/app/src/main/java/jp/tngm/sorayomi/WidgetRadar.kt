package jp.tngm.sorayomi

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.net.Uri
import android.util.AtomicFile
import org.json.JSONArray
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.URL
import java.util.concurrent.TimeUnit
import javax.net.ssl.HttpsURLConnection
import kotlin.math.PI
import kotlin.math.asinh
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.tan

internal object WidgetRadar {
    private const val BASE_ZOOM = 9
    private const val RAIN_ZOOM = 8
    private const val TILE = 256
    private const val MAP_WIDTH = 640
    private const val MAP_HEIGHT = 600
    private const val MAX_TILE_BYTES = 512 * 1024

    private const val NOWCAST = "https://www.jma.go.jp/bosai/jmatile/data/nowc"
    private const val DEM_PNG = "https://cyberjapandata.gsi.go.jp/xyz/dem_png"
    private const val JMA_MASK = "https://www.jma.go.jp/bosai/jmatile/data/map/none/none/none/surf/mask"

    private const val COLOR_SEA = 0xFF7F868D.toInt()
    private const val COLOR_LAND = 0xFFC3C6C9.toInt()
    private const val COLOR_PREF = 0xFFDEE0E2.toInt()
    private const val COLOR_BORDER_RGB = 0x0055595E

    private val imageLock = Any()

    data class Cached(
        val current: Bitmap?,
        val at: Long,
        val observedAt: Long,
        val failed: Boolean,
        val nowcast: NowcastCache? = null,
    )

    fun supported(place: WeatherPlace) = place.lat in 20.0..48.0 && place.lon in 122.0..155.0

    fun cached(context: Context, place: WeatherPlace): Cached = synchronized(imageLock) {
        val prefs = prefs(context)
        val at = prefs.getLong(place.key, 0)
        val observed = prefs.getLong("${place.key}:observed", 0)
        val failed = prefs.getBoolean("${place.key}:failed", false)
        val nowcast = decodeNowcastCache(prefs.getString("${place.key}:nowcast", null))
        val current = readImage(mapFile(context, place))
        Cached(
            current,
            if (current != null && observed > 0) at else 0L,
            if (current != null) observed else 0L,
            failed,
            nowcast,
        )
    }

    private fun readImage(file: AtomicFile): Bitmap? =
        if (!file.baseFile.isFile) null
        else runCatching { file.openRead().use { BitmapFactory.decodeStream(it) } }.getOrNull()

    fun creditIntent(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        0,
        Intent(Intent.ACTION_VIEW, Uri.parse("https://maps.gsi.go.jp/development/ichiran.html")),
        PendingIntent.FLAG_IMMUTABLE,
    )

    // false は通信や取得に失敗した場合。制限中・対象外は再試行不要。
    @Synchronized
    fun refresh(
        context: Context,
        place: WeatherPlace,
        force: Boolean,
        online: Boolean,
        prefetchedNowcast: NowcastCache? = null,
    ): Boolean {
        if (!supported(place)) return true
        val prefs = prefs(context)
        val key = place.key
        val now = System.currentTimeMillis()
        if (prefetchedNowcast != null && prefetchedNowcast.placeKey == key) {
            synchronized(imageLock) {
                prefs.edit().putString("$key:nowcast", encodeNowcastCache(prefetchedNowcast)).apply()
            }
        } else if (!isNowcastSupported(place)) {
            synchronized(imageLock) {
                prefs.edit().remove("$key:nowcast").apply()
            }
        }
        val at = prefs.getLong(key, 0)
        val hasCache = prefs.contains("$key:observed") && mapFile(context, place).baseFile.isFile
        if (!shouldRefreshRadar(now, at, force, prefs.getBoolean("$key:failed", false), hasCache)) {
            val savedNowcast = decodeNowcastCache(prefs.getString("$key:nowcast", null))
            val needsNowcast = prefetchedNowcast == null && isNowcastSupported(place) && online && (
                savedNowcast == null ||
                    savedNowcast.placeKey != key ||
                    now - savedNowcast.basetimeMs !in 0L until NOWCAST_REFRESH_INTERVAL_MS
                )
            if (needsNowcast) {
                val fresh = NowcastClient.fetch(place)
                if (fresh != null) {
                    synchronized(imageLock) {
                        prefs.edit().putString("$key:nowcast", encodeNowcastCache(fresh)).apply()
                    }
                }
            }
            return true
        }

        return runCatching {
            if (!online) throw IOException("通信できません")
            val n1Json = JSONArray(WeatherData.get("$NOWCAST/targetTimes_N1.json"))
            val frame = radarFrames(n1Json, "hrpns")
                .filter { it.baseTime == it.validTime }
                .maxByOrNull { it.validTime }
                ?: throw IOException("雨雲の観測時刻がありません")
            if (now - frame.validTime.toEpochMilli() !in -widgetRadarRefreshInterval..TimeUnit.HOURS.toMillis(2)) {
                throw IOException("雨雲の観測時刻が有効範囲外です")
            }

            val nowcast = when {
                prefetchedNowcast != null && prefetchedNowcast.placeKey == key -> prefetchedNowcast
                isNowcastSupported(place) -> runCatching { NowcastClient.fetch(place, prefetchedN1 = n1Json) }.getOrNull()
                else -> null
            }

            val base = loadOrBuildBasemap(context, place)
            val baseBitmap = base.first
            val borderBitmap = base.second
            try {
                val output = compose(place, frame, baseBitmap, borderBitmap)
                try {
                    val saved = System.currentTimeMillis()
                    synchronized(imageLock) {
                        writeImage(mapFile(context, place), output)
                        val editor = prefs.edit()
                            .putLong(key, saved)
                            .putLong("$key:observed", frame.validTime.toEpochMilli())
                            .putBoolean("$key:failed", false)
                            .remove("$key:stripAt")
                            .remove("$key:stripFailed")
                        if (nowcast != null) {
                            editor.putString("$key:nowcast", encodeNowcastCache(nowcast))
                        }
                        editor.apply()
                    }
                } finally {
                    output.recycle()
                }
            } finally {
                baseBitmap.recycle()
                borderBitmap.recycle()
            }
        }.onFailure {
            prefs.edit().putBoolean("$key:failed", true).apply()
        }.isSuccess
    }

    fun prune(context: Context, activePlaces: Collection<WeatherPlace>) {
        synchronized(imageLock) {
            val dir = mapsDir(context)
            if (!dir.isDirectory) return
            val keep = buildSet {
                for (place in activePlaces) {
                    add(mapFileName(place))
                    add(baseFileName(place))
                    add(borderFileName(place))
                }
            }
            val files = dir.listFiles() ?: return
            for (file in files) {
                if (file.isFile && file.name !in keep) {
                    runCatching { file.delete() }
                }
            }
        }
    }

    private fun loadOrBuildBasemap(context: Context, place: WeatherPlace): Pair<Bitmap, Bitmap> {
        val baseFile = baseFile(context, place)
        val borderFile = borderFile(context, place)
        val cachedBase = synchronized(imageLock) { readImage(baseFile) }
        val cachedBorder = synchronized(imageLock) { readImage(borderFile) }
        if (cachedBase != null && cachedBorder != null) {
            return cachedBase to cachedBorder
        }
        cachedBase?.recycle()
        cachedBorder?.recycle()

        val (baseBitmap, borderBitmap) = buildBasemap(place)
        try {
            synchronized(imageLock) {
                writeImage(baseFile, baseBitmap)
                writeImage(borderFile, borderBitmap)
            }
            return baseBitmap to borderBitmap
        } catch (error: Exception) {
            baseBitmap.recycle()
            borderBitmap.recycle()
            throw error
        }
    }

    private fun buildBasemap(place: WeatherPlace): Pair<Bitmap, Bitmap> {
        val (originX, originY) = originAtZoom9(place)
        val size = MAP_WIDTH * MAP_HEIGHT
        val isLand = BooleanArray(size)
        val isBorder = BooleanArray(size)
        val borderPixels = IntArray(size)
        val row = IntArray(TILE)

        val tileXStart = floorDiv(originX, TILE)
        val tileXEnd = floorDiv(originX + MAP_WIDTH - 1, TILE)
        val tileYStart = floorDiv(originY, TILE)
        val tileYEnd = floorDiv(originY + MAP_HEIGHT - 1, TILE)

        for (ty in tileYStart..tileYEnd) {
            for (tx in tileXStart..tileXEnd) {
                val dx = tx * TILE - originX
                val dy = ty * TILE - originY
                val x0 = maxOf(0, -dx)
                val y0 = maxOf(0, -dy)
                val x1 = minOf(TILE, MAP_WIDTH - dx)
                val y1 = minOf(TILE, MAP_HEIGHT - dy)
                if (x0 >= x1 || y0 >= y1) continue
                val copyW = x1 - x0

                val dem = tile("$DEM_PNG/$BASE_ZOOM/$tx/$ty.png", missingIsClear = true, premultiplied = false)
                if (dem != null) {
                    try {
                        for (ly in y0 until y1) {
                            dem.getPixels(row, 0, TILE, x0, ly, copyW, 1)
                            val dstRow = (dy + ly) * MAP_WIDTH + dx + x0
                            for (i in 0 until copyW) {
                                val p = row[i]
                                val a = (p ushr 24) and 0xFF
                                val r = (p ushr 16) and 0xFF
                                val g = (p ushr 8) and 0xFF
                                val b = p and 0xFF
                                val isSea = a == 0 || (r == 128 && g == 0 && b == 0)
                                isLand[dstRow + i] = !isSea
                            }
                        }
                    } finally {
                        dem.recycle()
                    }
                }

                val mask = tile("$JMA_MASK/$BASE_ZOOM/$tx/$ty.png", missingIsClear = true, premultiplied = false)
                if (mask != null) {
                    try {
                        for (ly in y0 until y1) {
                            mask.getPixels(row, 0, TILE, x0, ly, copyW, 1)
                            val dstRow = (dy + ly) * MAP_WIDTH + dx + x0
                            for (i in 0 until copyW) {
                                val p = row[i]
                                val a = (p ushr 24) and 0xFF
                                if (a < 32) continue
                                val r = (p ushr 16) and 0xFF
                                val g = (p ushr 8) and 0xFF
                                val b = p and 0xFF
                                val sum = r + g + b
                                // 黒い線（県境・海岸線）のみ濃い灰で描画し、白いふち取りは描かない。
                                if (sum < 360) {
                                    borderPixels[dstRow + i] = (a shl 24) or COLOR_BORDER_RGB
                                    if (a >= 64) isBorder[dstRow + i] = true
                                }
                            }
                        }
                    } finally {
                        mask.recycle()
                    }
                }
            }
        }

        val pref = fillPrefecture(MAP_WIDTH, MAP_HEIGHT, MAP_WIDTH / 2, MAP_HEIGHT / 2, isLand, isBorder)
        val basePixels = IntArray(size) { i ->
            when {
                !isLand[i] -> COLOR_SEA
                pref[i] -> COLOR_PREF
                else -> COLOR_LAND
            }
        }
        val baseBitmap = Bitmap.createBitmap(MAP_WIDTH, MAP_HEIGHT, Bitmap.Config.ARGB_8888)
        baseBitmap.setPixels(basePixels, 0, MAP_WIDTH, 0, 0, MAP_WIDTH, MAP_HEIGHT)
        val borderBitmap = Bitmap.createBitmap(MAP_WIDTH, MAP_HEIGHT, Bitmap.Config.ARGB_8888)
        borderBitmap.setPixels(borderPixels, 0, MAP_WIDTH, 0, 0, MAP_WIDTH, MAP_HEIGHT)
        return baseBitmap to borderBitmap
    }

    private fun compose(place: WeatherPlace, frame: RadarFrame, baseBitmap: Bitmap, borderBitmap: Bitmap): Bitmap {
        val (originX, originY) = originAtZoom9(place)
        val z8Left = floor(originX / 2.0).toInt()
        val z8Top = floor(originY / 2.0).toInt()
        val z8Right = kotlin.math.ceil((originX + MAP_WIDTH) / 2.0).toInt()
        val z8Bottom = kotlin.math.ceil((originY + MAP_HEIGHT) / 2.0).toInt()
        val z8W = (z8Right - z8Left).coerceAtLeast(1)
        val z8H = (z8Bottom - z8Top).coerceAtLeast(1)

        val rainScratch = Bitmap.createBitmap(z8W, z8H, Bitmap.Config.ARGB_8888)
        try {
            val scratchCanvas = Canvas(rainScratch)
            val scratchPaint = Paint(Paint.ANTI_ALIAS_FLAG)
            val txStart = floorDiv(z8Left, TILE)
            val txEnd = floorDiv(z8Right - 1, TILE)
            val tyStart = floorDiv(z8Top, TILE)
            val tyEnd = floorDiv(z8Bottom - 1, TILE)
            val sourceBase = "$NOWCAST/${frame.base}/none/${frame.valid}/surf/hrpns"
            for (ty in tyStart..tyEnd) {
                for (tx in txStart..txEnd) {
                    val rain = tile("$sourceBase/$RAIN_ZOOM/$tx/$ty.png", missingIsClear = true) ?: continue
                    try {
                        scratchCanvas.drawBitmap(rain, (tx * TILE - z8Left).toFloat(), (ty * TILE - z8Top).toFloat(), scratchPaint)
                    } finally {
                        rain.recycle()
                    }
                }
            }

            val output = Bitmap.createBitmap(MAP_WIDTH, MAP_HEIGHT, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(output)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

            // 1. 陸海・県
            paint.alpha = 255
            canvas.drawBitmap(baseBitmap, 0f, 0f, paint)

            // 2. 雨雲（ズーム8を2倍に滑らか拡大、alpha 235）
            paint.alpha = 235
            val src = Rect(0, 0, z8W, z8H)
            val dstLeft = z8Left * 2f - originX
            val dstTop = z8Top * 2f - originY
            val dst = RectF(dstLeft, dstTop, dstLeft + z8W * 2f, dstTop + z8H * 2f)
            canvas.drawBitmap(rainScratch, src, dst, paint)

            // 3. 境界線
            paint.alpha = 255
            canvas.drawBitmap(borderBitmap, 0f, 0f, paint)

            // 4. 現在地の赤いピン（約 40×54 画素、先端が中央）
            drawLocationPin(canvas, MAP_WIDTH / 2f, MAP_HEIGHT / 2f)
            return output
        } finally {
            rainScratch.recycle()
        }
    }

    private fun drawLocationPin(canvas: Canvas, tipX: Float, tipY: Float) {
        val w = 40f
        val h = 54f
        val radius = w / 2f - 2f
        val headY = tipY - h + radius + 2f
        val pinPath = Path().apply {
            moveTo(tipX, tipY)
            cubicTo(tipX - 5f, tipY - 12f, tipX - radius, headY + radius * 0.9f, tipX - radius, headY)
            arcTo(RectF(tipX - radius, headY - radius, tipX + radius, headY + radius), 180f, 180f, false)
            cubicTo(tipX + radius, headY + radius * 0.9f, tipX + 5f, tipY - 12f, tipX, tipY)
            close()
        }
        val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x44000000
            style = Paint.Style.FILL
        }
        canvas.drawOval(RectF(tipX - 10f, tipY - 3f, tipX + 10f, tipY + 4f), shadow)

        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(229, 57, 53)
            style = Paint.Style.FILL
        }
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 3f
            strokeJoin = Paint.Join.ROUND
        }
        canvas.drawPath(pinPath, fill)
        canvas.drawPath(pinPath, stroke)

        val inner = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        canvas.drawCircle(tipX, headY, 7f, inner)
    }

    private fun originAtZoom9(place: WeatherPlace): Pair<Int, Int> {
        val world = TILE * (1 shl BASE_ZOOM)
        val centerX = ((place.lon + 180) / 360 * world).roundToInt()
        val centerY = ((1 - asinh(tan(place.lat * PI / 180)) / PI) / 2 * world).roundToInt()
        return (centerX - MAP_WIDTH / 2) to (centerY - MAP_HEIGHT / 2)
    }

    private fun floorDiv(a: Int, b: Int): Int = Math.floorDiv(a, b)

    private fun prefs(context: Context) = context.getSharedPreferences("widget_radar", Context.MODE_PRIVATE)

    private fun mapsDir(context: Context): File = File(context.cacheDir, "weather-maps")

    private fun mapFileName(place: WeatherPlace) = "${place.lat}_${place.lon}.png"
    private fun baseFileName(place: WeatherPlace) = "base_${place.lat}_${place.lon}.png"
    private fun borderFileName(place: WeatherPlace) = "border_${place.lat}_${place.lon}.png"

    private fun mapFile(context: Context, place: WeatherPlace): AtomicFile =
        AtomicFile(File(mapsDir(context), mapFileName(place)))

    private fun baseFile(context: Context, place: WeatherPlace): AtomicFile =
        AtomicFile(File(mapsDir(context), baseFileName(place)))

    private fun borderFile(context: Context, place: WeatherPlace): AtomicFile =
        AtomicFile(File(mapsDir(context), borderFileName(place)))

    private fun writeImage(file: AtomicFile, image: Bitmap) {
        file.baseFile.parentFile?.mkdirs()
        val output = file.startWrite()
        try {
            if (!image.compress(Bitmap.CompressFormat.PNG, 100, output)) throw IOException("雨雲画像の保存失敗")
            file.finishWrite(output)
        } catch (error: Exception) {
            file.failWrite(output)
            throw error
        }
    }

    private fun tile(url: String, missingIsClear: Boolean = false, premultiplied: Boolean = true): Bitmap? {
        val connection = URL(url).openConnection() as HttpsURLConnection
        return try {
            connection.connectTimeout = 4_000
            connection.readTimeout = 4_000
            connection.instanceFollowRedirects = false
            when (val status = connection.responseCode) {
                200 -> {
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
                    if (bounds.outWidth != TILE || bounds.outHeight != TILE) {
                        throw IOException("画像タイルのサイズが不正です")
                    }
                    val decodeOptions = BitmapFactory.Options().apply {
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                        inPremultiplied = premultiplied
                    }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions)
                        ?: throw IOException("画像タイルを読み込めません")
                }
                404 -> if (missingIsClear) null else throw IOException("地図タイルがありません")
                else -> throw IOException("HTTP $status")
            }
        } finally {
            connection.disconnect()
        }
    }
}
