package jp.tngm.sorayomi

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.util.SizeF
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
    fun temperature(context: Context, size: SizeF, series: TemperatureSeries): Bitmap {
        val width = (size.width - 16).roundToInt().coerceAtLeast(128)
        val height = (size.height - 40).roundToInt().coerceAtLeast(36)
        return bitmap(context, width, height, 48_000) { canvas ->
            val muted = context.getColor(R.color.widget_muted)
            val accent = context.getColor(R.color.widget_border)
            val rainColor = context.getColor(R.color.widget_rain_medium)
            val text = textPaint(muted, 9f)
            val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            val values = (series.future + series.past).mapNotNull { it?.temperature?.takeIf(Double::isFinite) }
            val ticks = temperatureAxisTicks(values.minOrNull() ?: 0.0, values.maxOrNull() ?: 0.0)
            val topValue = ticks.first()
            val bottomValue = ticks.last()
            val high = series.highest
            val low = series.lowest
            val guides = listOfNotNull(high?.let { it to R.color.widget_high },
                low?.takeIf { it.value != high?.value }?.let { it to R.color.widget_low })
            val guideLabels = guides.map { (point, color) ->
                val prefix = if (color == R.color.widget_high) "最高 " else "最低 "
                Triple(point, color, prefix + String.format(Locale.JAPAN, "%.1f℃", point.value))
            }
            val step = if (width >= 235) 3 else 6
            val showIcons = height >= 68
            val showRain = showIcons && height >= 90 && (0..24 step step).any { formatHourRain(series.future[it]?.rain) != null }
            val showLegend = height >= 82 && width >= 175
            val top = 5f
            val bottom = height - (if (showIcons) 26f else 13f) - (if (showRain) 9f else 0f) - (if (showLegend) 12f else 0f)
            val leftMargin = ticks.maxOf { text.measureText("${it.roundToInt()}°") } + 4f
            val left = maxOf(18f, leftMargin)
            val rightMargin = maxOf(54f, guideLabels.maxOfOrNull { text.measureText(it.third) + 7f } ?: 54f)
            val right = (width - rightMargin).coerceAtLeast(left + 60f)
            fun x(index: Int) = left + (right - left) * index / 24f
            fun y(value: Double) = bottom - ((value - bottomValue) / (topValue - bottomValue)).toFloat() * (bottom - top)

            stroke.color = context.getColor(R.color.widget_grid)
            stroke.strokeWidth = 0.8f
            text.color = muted
            text.textAlign = Paint.Align.RIGHT
            for (tick in ticks) {
                val line = y(tick)
                canvas.drawLine(left, line, right, line, stroke)
                canvas.drawText("${tick.roundToInt()}°", left - 3f, (line + 3f).coerceIn(9f, bottom), text)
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

            for ((point, color, _) in guideLabels) {
                stroke.color = context.getColor(color)
                canvas.drawLine(left, y(point.value), right, y(point.value), stroke)
            }
            line(series.past, true)
            line(series.future, false)

            val maxHighY = if (guideLabels.size > 1) bottom - 10f else bottom
            val highLabelY = high?.let { (y(it.value) + 3f).coerceIn(9f, maxHighY) } ?: 0f
            for ((point, color, label) in guideLabels) {
                text.color = context.getColor(color)
                text.textAlign = Paint.Align.LEFT
                val baseline = if (color == R.color.widget_low) max(highLabelY + 10f, y(point.value) + 3f).coerceAtMost(bottom) else highLabelY
                canvas.drawCircle(x(point.index), y(point.value), 2.6f, text)
                canvas.drawText(label, right + 4f, baseline, text)
            }

            text.color = muted
            text.textAlign = Paint.Align.CENTER
            val iconSize = minOf(14, (width - 51) / 9)
            for (index in 0..24 step step) {
                val sample = series.future[index]
                val middle = x(index)
                canvas.drawText("${series.start.plusHours(index.toLong()).hour}時", middle, bottom + 10f, text)
                if (!showIcons) continue
                val icon = widgetIcon(sample?.code ?: -1, sample?.daylight ?: true)
                context.getDrawable(icon.image)?.apply {
                    val x = middle.roundToInt() - iconSize / 2
                    val y = bottom.roundToInt() + 12
                    setBounds(x, y, x + iconSize, y + iconSize)
                    draw(canvas)
                }
                if (showRain) {
                    formatHourRain(sample?.rain)?.let { rainLabel ->
                        text.color = rainColor
                        text.textSize = 8f
                        canvas.drawText(rainLabel, middle, bottom + 12f + iconSize + 8f, text)
                        text.textSize = 9f
                        text.color = muted
                    }
                }
            }

            if (!showLegend) return@bitmap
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

    fun rain(context: Context, widgetWidth: Int, period: List<Double?>, hasMap: Boolean): Bitmap {
        val width = (if (hasMap) (widgetWidth - 15) / 2 - 6 else widgetWidth - 16).coerceIn(90, 640)
        return bitmap(context, width, 47, 32_000) { canvas ->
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
                period.all { it == null } -> "雨量データなし"
                anyWet && period.any { it == null } -> "雨量（一部欠測）"
                anyWet -> "雨量（濃いほど強い）"
                period.any { it == null } -> "一部の時間帯は欠測"
                else -> "雨なし"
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

    fun rainTimeline(context: Context, chartWidth: Int, chartHeight: Int, timeline: RainTimeline): Bitmap {
        val width = chartWidth.coerceAtLeast(128)
        val height = chartHeight.coerceAtLeast(19)
        return bitmap(context, width, height, 48_000) { canvas ->
            val muted = context.getColor(R.color.widget_muted)
            val text = textPaint(muted, 9f)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            val wet = context.getColor(R.color.widget_rain_medium)
            val grid = context.getColor(R.color.widget_grid)
            val maxRate = timeline.maxRainRate()
            val scale = rainTimelineScale(maxRate)
            val showYAxis = height >= 30
            val showHeader = height >= 36
            val top = if (showHeader) 10f else 2f
            val baseline = height - 12f
            val leftMargin = if (!showYAxis) 2f else maxOf(22f, text.measureText("${formatScaleTick(scale.top)}mm/h") + 4f)
            val available = (width - leftMargin - 4f).coerceAtLeast(60f)
            val divider = available * 0.39f
            fun position(minute: Int): Float = leftMargin + if (minute <= 120) divider * minute / 120f
                else divider + (available - divider) * (minute - 120) / 720f

            paint.color = grid
            paint.strokeWidth = 0.8f
            canvas.drawLine(leftMargin, baseline, width - 2f, baseline, paint)
            canvas.drawLine(position(120), top, position(120), baseline, paint)

            val ticksToDraw = if (!showYAxis) emptyList() else if (baseline - top >= 20f) scale.ticks else listOf(scale.top)
            text.textAlign = Paint.Align.RIGHT
            for (tick in ticksToDraw) {
                val ty = (baseline - (tick / scale.top).toFloat() * (baseline - top)).coerceIn(top, baseline)
                canvas.drawLine(leftMargin, ty, width - 2f, ty, paint)
                val label = if (tick == scale.top) "${formatScaleTick(tick)}mm/h" else formatScaleTick(tick)
                canvas.drawText(label, leftMargin - 3f, max(top + 7f, ty + 3f), text)
            }
            if (showHeader && maxRate != null && maxRate >= 0.05) {
                canvas.drawText("最大 ${formatRainRate(maxRate)}", width - 2f, 8f, text)
            }

            for (bar in timeline.bars) {
                val start = position(bar.start)
                val end = position(bar.end)
                val gap = minOf(1f, (end - start) / 5f)
                val amount = bar.rate
                if (amount == null) {
                    paint.color = muted
                    canvas.drawLine(start + gap, baseline - 1f, end - gap, baseline - 5f, paint)
                } else if (amount > 0) {
                    val barHeight = maxOf(2f, minOf(1.0, amount / scale.top).toFloat() * (baseline - top))
                    paint.color = wet
                    canvas.drawRect(start + gap, baseline - barHeight, end - gap, baseline, paint)
                }
            }
            if (maxRate != null && maxRate < 0.05 && timeline.bars.all { it.rate != null } && baseline - top >= 14f) {
                text.textAlign = Paint.Align.CENTER
                canvas.drawText("雨の予報なし", leftMargin + available / 2f, (top + baseline) / 2f + 3f, text)
            }

            val axisLabels = rainTimelineAxisLabels(timeline.now, includeMid = available >= 150f)
            axisLabels.forEachIndexed { index, (minute, label) ->
                text.textAlign = when (index) {
                    0 -> Paint.Align.LEFT
                    axisLabels.lastIndex -> Paint.Align.RIGHT
                    else -> Paint.Align.CENTER
                }
                val x = if (index == axisLabels.lastIndex) width - 2f else position(minute)
                canvas.drawText(label, x, height - 2f, text)
            }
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
