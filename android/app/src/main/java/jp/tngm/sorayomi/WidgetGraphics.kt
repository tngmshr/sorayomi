package jp.tngm.sorayomi

import android.appwidget.AppWidgetManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.os.Bundle
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal enum class WidgetIcon(val image: Int) {
    SUN(R.drawable.widget_sun), PARTLY(R.drawable.widget_partly), CLOUD(R.drawable.widget_cloud),
    NIGHT(R.drawable.widget_night), FOG(R.drawable.widget_fog), RAIN(R.drawable.widget_rain),
    SNOW(R.drawable.widget_snow), STORM(R.drawable.widget_storm), MISSING(R.drawable.widget_missing),
}

internal fun widgetIcon(code: Int, daylight: Boolean = true): WidgetIcon = when (code) {
    0, 1 -> if (daylight) WidgetIcon.SUN else WidgetIcon.NIGHT
    2 -> if (daylight) WidgetIcon.PARTLY else WidgetIcon.CLOUD
    3 -> WidgetIcon.CLOUD
    45, 48 -> WidgetIcon.FOG
    in 51..67, in 80..82 -> WidgetIcon.RAIN
    in 71..77, 85, 86 -> WidgetIcon.SNOW
    in 95..99 -> WidgetIcon.STORM
    else -> WidgetIcon.MISSING
}

internal object WidgetGraphics {
    fun temperature(context: Context, options: Bundle, series: TemperatureSeries): Bitmap {
        val width = (options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 290) - 16).coerceIn(204, 640)
        val height = (options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 154) - 40).coerceIn(86, 210)
        return bitmap(context, width, height, 190_000) { canvas ->
            val muted = context.getColor(R.color.widget_muted)
            val accent = context.getColor(R.color.widget_border)
            val text = textPaint(muted, 9f)
            val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            val values = (series.future + series.past).mapNotNull { it?.temperature?.takeIf(Double::isFinite) }
            val bottomValue = floor((values.minOrNull() ?: 0.0) - 1)
            val topValue = ceil((values.maxOrNull() ?: 0.0) + 1)
            val top = 5f
            val bottom = height - 36f
            val left = 14f
            val right = width - 37f
            fun x(index: Int) = left + (right - left) * index / 24f
            fun y(value: Double) = bottom - ((value - bottomValue) / (topValue - bottomValue)).toFloat() * (bottom - top)

            stroke.color = context.getColor(R.color.widget_grid)
            stroke.strokeWidth = 0.8f
            for (step in 0..3) {
                val line = top + (bottom - top) * step / 3
                canvas.drawLine(left, line, right, line, stroke)
            }

            fun line(hours: List<WidgetHour?>, past: Boolean) {
                val path = Path()
                var connected = false
                stroke.color = if (past) muted else accent
                stroke.strokeWidth = if (past) 1.45f else 2.05f
                stroke.pathEffect = if (past) DashPathEffect(floatArrayOf(1f, 3f), 0f) else null
                hours.forEachIndexed { index, sample ->
                    val temperature = sample?.temperature?.takeIf(Double::isFinite)
                    if (temperature == null) connected = false
                    else {
                        if (connected) path.lineTo(x(index), y(temperature))
                        else path.moveTo(x(index), y(temperature))
                        connected = true
                    }
                }
                canvas.drawPath(path, stroke)
                val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = stroke.color }
                hours.forEachIndexed { index, sample ->
                    val value = sample?.temperature?.takeIf(Double::isFinite) ?: return@forEachIndexed
                    if (hours.getOrNull(index - 1)?.temperature == null && hours.getOrNull(index + 1)?.temperature == null) {
                        canvas.drawCircle(x(index), y(value), 1.4f, dot)
                    }
                }
            }

            val high = series.highest
            val low = series.lowest
            val guides = listOfNotNull(high?.let { it to R.color.widget_high },
                low?.takeIf { it.value != high?.value }?.let { it to R.color.widget_low })
            for ((point, color) in guides) {
                stroke.color = context.getColor(color)
                canvas.drawLine(left, y(point.value), right, y(point.value), stroke)
            }
            line(series.past, true)
            line(series.future, false)

            val highLabelY = high?.let { (y(it.value) + 3f).coerceIn(9f, bottom - 8f) } ?: 0f
            for ((point, color) in guides) {
                text.color = context.getColor(color)
                text.textAlign = Paint.Align.LEFT
                val baseline = if (color == R.color.widget_low) max(highLabelY + 10f, y(point.value) + 3f) else highLabelY
                canvas.drawCircle(x(point.index), y(point.value), 2.6f, text)
                canvas.drawText(String.format(Locale.JAPAN, "%.1f℃", point.value), right + 4f, baseline, text)
            }

            text.color = muted
            text.textAlign = Paint.Align.CENTER
            val iconSize = minOf(14, (width - 51) / 9)
            for (index in 0..24 step 3) {
                val sample = series.future[index]
                val middle = x(index)
                canvas.drawText("${series.start.plusHours(index.toLong()).hour}時", middle, bottom + 10f, text)
                val icon = widgetIcon(sample?.code ?: -1, sample?.daylight ?: true)
                context.getDrawable(icon.image)?.apply {
                    val x = middle.roundToInt() - iconSize / 2
                    val y = bottom.roundToInt() + 12
                    setBounds(x, y, x + iconSize, y + iconSize)
                    draw(canvas)
                }
            }

            text.textAlign = Paint.Align.LEFT
            val legend = listOf("今後24時間" to accent, "過去24時間" to muted)
            val legendWidth = legend.sumOf { (text.measureText(it.first) + 30).toDouble() }.toFloat() - 8
            var legendX = (width - legendWidth) / 2
            val legendY = height - 2f
            for ((label, color) in legend) {
                stroke.color = color
                stroke.strokeWidth = 1.6f
                stroke.pathEffect = if (label == "過去24時間") DashPathEffect(floatArrayOf(1f, 3f), 0f) else null
                canvas.drawLine(legendX, legendY - 3, legendX + 16f, legendY - 3, stroke)
                canvas.drawText(label, legendX + 20f, legendY, text)
                legendX += text.measureText(label) + 30f
            }
        }
    }

    fun rain(context: Context, options: Bundle, period: List<Double?>, hasMap: Boolean): Bitmap {
        val widgetWidth = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 290)
        val width = (if (hasMap) (widgetWidth - 15) / 2 - 6 else widgetWidth - 16).coerceIn(90, 640)
        return bitmap(context, width, 47, 65_000) { canvas ->
            val text = textPaint(context.getColor(R.color.widget_muted), 9f)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            val names = listOf("−1h", "現在", "+1h", "+2h", "+3h")
            val left = 3f
            val span = width - left * 2
            val bandTop = 13f
            val bandBottom = if (hasMap) 29f else 32f
            val cell = span / period.size
            val anyWet = period.any { it != null && it >= 0.1 }
            val caption = when {
                period.all { it == null } -> "降水データなし"
                anyWet && period.any { it == null } -> "降水量（一部欠測）"
                anyWet -> "降水量（濃いほど強い）"
                period.any { it == null } -> "一部の時間帯は欠測"
                else -> "降水なし"
            }
            canvas.drawText(caption, left, 9f, text)
            period.forEachIndexed { index, intensity ->
                val x = left + index * cell
                paint.color = context.getColor(when {
                    intensity == null -> R.color.widget_grid
                    intensity < 0.1 -> R.color.widget_rain_dry
                    intensity < 2 -> R.color.widget_rain_light
                    intensity < 8 -> R.color.widget_rain_medium
                    else -> R.color.widget_rain_heavy
                })
                canvas.drawRect(x, bandTop, x + cell, bandBottom, paint)
                if (intensity == null) {
                    paint.color = text.color
                    canvas.drawLine(x + 1f, bandBottom - 2, x + cell - 1f, bandTop + 2, paint)
                }
            }
            paint.color = text.color
            for ((index, label) in names.withIndex()) {
                val x = left + span * index / 4f
                canvas.drawLine(x, if (index == 1) bandTop else bandBottom, x, bandBottom + 3, paint)
                text.textAlign = when (index) {
                    0 -> Paint.Align.LEFT
                    4 -> Paint.Align.RIGHT
                    else -> Paint.Align.CENTER
                }
                canvas.drawText(label, x, 44f, text)
            }
        }
    }

    fun rainTimeline(context: Context, options: Bundle, timeline: RainTimeline): Bitmap {
        val width = (options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 280) - 14).coerceIn(200, 600)
        val height = (options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 74) - 37).coerceIn(29, 90)
        return bitmap(context, width, height, 90_000) { canvas ->
            val text = textPaint(context.getColor(R.color.widget_muted), 9f)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            val wet = context.getColor(R.color.widget_rain_medium)
            val grid = context.getColor(R.color.widget_grid)
            val baseline = height - 13f
            val available = width - 4f
            val divider = available * 0.39f
            val maximum = maxOf(1.0, timeline.bars.mapNotNull { it.rate }.maxOrNull() ?: 1.0)
            fun position(minute: Int): Float = 2f + if (minute <= 120) divider * minute / 120f
                else divider + (available - divider) * (minute - 120) / 720f

            paint.color = grid
            canvas.drawLine(2f, baseline, width - 2f, baseline, paint)
            canvas.drawLine(position(120), 1f, position(120), baseline, paint)
            for (bar in timeline.bars) {
                val start = position(bar.start)
                val end = position(bar.end)
                val gap = minOf(1f, (end - start) / 5f)
                val amount = bar.rate
                if (amount == null) {
                    paint.color = text.color
                    canvas.drawLine(start + gap, baseline - 1f, end - gap, baseline - 5f, paint)
                } else if (amount > 0) {
                    val barHeight = maxOf(2f, (amount / maximum).toFloat() * (baseline - 2f))
                    paint.color = wet
                    canvas.drawRect(start + gap, baseline - barHeight, end - gap, baseline, paint)
                }
            }
            canvas.drawText("今", 2f, height - 2f, text)
            text.textAlign = Paint.Align.CENTER
            canvas.drawText("+2時間", position(120), height - 2f, text)
            text.textAlign = Paint.Align.RIGHT
            canvas.drawText("+14時間", width - 2f, height - 2f, text)
        }
    }

    fun weatherLine(cat: WeatherCat?): String = when (cat) {
        WeatherCat.SUNNY -> "晴れ間がありそう"
        WeatherCat.CLOUDY -> "雲が広がりそう"
        WeatherCat.RAIN -> "雨の空。傘を忘れずに"
        WeatherCat.SNOW -> "雪の空。足元に気をつけて"
        WeatherCat.STORM -> "荒れた天気に気をつけて"
        WeatherCat.HOT -> "暑い日。こまめに水分を"
        WeatherCat.COLD -> "寒い日。暖かい服装で"
        WeatherCat.NIGHT -> "夜の空模様をチェック"
        null -> "天気の情報がありません"
    }

    private fun textPaint(color: Int, size: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        textSize = size
        typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    }

    private fun bitmap(context: Context, width: Int, height: Int, maxPixels: Int, draw: (Canvas) -> Unit): Bitmap {
        val scale = minOf(context.resources.displayMetrics.density, sqrt(maxPixels.toFloat() / (width * height)))
        val image = Bitmap.createBitmap(max(1, (width * scale).toInt()), max(1, (height * scale).toInt()), Bitmap.Config.ARGB_8888)
        draw(Canvas(image).apply { scale(scale, scale) })
        return image
    }
}
