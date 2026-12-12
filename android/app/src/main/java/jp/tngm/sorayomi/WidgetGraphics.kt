package jp.tngm.sorayomi

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.SizeF
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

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
    const val DEFAULT_MAX_PIXELS = 350_000

    fun temperature(
        context: Context,
        size: SizeF,
        series: TemperatureSeries,
        quality: Float = 1f,
        maxPixels: Int = DEFAULT_MAX_PIXELS,
    ): Bitmap {
        val width = (size.width - 16).roundToInt().coerceAtLeast(128)
        val height = (size.height - 40).roundToInt().coerceAtLeast(36)
        return bitmap(context, width, height, maxPixels, quality) { canvas ->
            val textColor = context.getColor(R.color.widget_text)
            val muted = context.getColor(R.color.widget_muted)
            val accent = context.getColor(R.color.widget_border)
            val rainColor = context.getColor(R.color.widget_rain_medium)
            val axisSize = if (height < 76) 9.5f else 10.5f
            val valueSize = if (height < 76) 9f else 10f
            val subSize = 9f
            val axisPaint = textPaint(muted, axisSize)
            val valuePaint = textPaint(textColor, valueSize)
            val subPaint = textPaint(muted, subSize)
            val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            val values = (series.future + series.past).mapNotNull { it?.temperature?.takeIf(Double::isFinite) }
            val ticks = temperatureAxisTicks(values.minOrNull() ?: 0.0, values.maxOrNull() ?: 0.0)
            val topValue = ticks.first()
            val bottomValue = ticks.last()
            val step = if (width >= 235) 3 else 6
            val top = 15f
            val timeRowH = 13f
            val minPlotH = 42f
            var rem = height - top - minPlotH - timeRowH
            val iconRowH = 15f
            val popRowH = 11f
            val rainRowH = 10f
            val legendRowH = 12f
            val showIcons = rem >= iconRowH
            if (showIcons) rem -= iconRowH
            val hasPop = (0..24 step step).any { formatHourProbability(series.future[it]?.precipitationProbability) != null }
            val showPop = showIcons && hasPop && rem >= popRowH
            if (showPop) rem -= popRowH
            val hasRain = (0..24 step step).any { formatHourRain(series.future[it]?.rain) != null }
            val showRain = showIcons && hasRain && rem >= rainRowH
            if (showRain) rem -= rainRowH
            val showLegend = width >= 175 && rem >= legendRowH
            val bottom = (height - timeRowH - (if (showIcons) iconRowH else 0f) -
                (if (showPop) popRowH else 0f) - (if (showRain) rainRowH else 0f) -
                (if (showLegend) legendRowH else 0f)).coerceAtLeast(top + 16f)
            val left = maxOf(24f, ticks.maxOf { axisPaint.measureText("${it.roundToInt()}°") } + 5f)
            val right = (width - 14f).coerceAtLeast(left + 60f)
            fun x(index: Int) = left + (right - left) * index / 24f
            fun y(value: Double) = bottom - ((value - bottomValue) / (topValue - bottomValue)).toFloat() * (bottom - top)

            // 0℃ 未満の範囲をごく薄い青の帯で示す。
            if (bottomValue < 0.0) {
                val subzeroTop = y(0.0).coerceIn(top, bottom)
                if (bottom > subzeroTop) {
                    val band = Paint().apply { color = context.getColor(R.color.widget_subzero) }
                    canvas.drawRect(left, subzeroTop, right, bottom, band)
                }
            }

            axisPaint.textAlign = Paint.Align.RIGHT
            for (tick in ticks) {
                val line = y(tick)
                val isZero = tick == 0.0
                stroke.color = context.getColor(if (isZero) R.color.widget_zero_line else R.color.widget_grid)
                stroke.strokeWidth = if (isZero) 1.4f else 0.75f
                stroke.pathEffect = null
                canvas.drawLine(left, line, right, line, stroke)
                axisPaint.color = if (isZero) textColor else muted
                axisPaint.typeface = Typeface.create("sans-serif", if (isZero) Typeface.BOLD else Typeface.NORMAL)
                canvas.drawText("${tick.roundToInt()}°", left - 3f, (line + axisSize * 0.35f).coerceIn(top + 2f, bottom), axisPaint)
            }

            val placedLabels = mutableListOf<RectF>()
            val nowMinutes = ChronoUnit.MINUTES.between(series.start, series.now).coerceIn(0L, 60L)
            val nowX = left + (right - left) * (nowMinutes / 60f) / 24f
            stroke.color = accent
            stroke.alpha = 165
            stroke.strokeWidth = 1.1f
            stroke.pathEffect = DashPathEffect(floatArrayOf(2.5f, 2.5f), 0f)
            canvas.drawLine(nowX, top, nowX, bottom, stroke)
            stroke.alpha = 255

            valuePaint.color = accent
            valuePaint.typeface = Typeface.create("sans-serif", Typeface.BOLD)
            valuePaint.textAlign = Paint.Align.LEFT
            val nowWidth = valuePaint.measureText("今")
            val nowLabelX = minOf(nowX + 3f, width - nowWidth - 2f)
            val nowBaseline = top - 3f
            canvas.drawText("今", nowLabelX, nowBaseline, valuePaint)
            placedLabels += RectF(nowLabelX - 2f, nowBaseline - valueSize, nowLabelX + nowWidth + 2f, nowBaseline + 2f)

            fun line(hours: List<WidgetHour?>, past: Boolean) {
                val path = Path()
                var connected = false
                stroke.color = if (past) muted else accent
                stroke.strokeWidth = if (past) 1.5f else 2.4f
                stroke.pathEffect = if (past) DashPathEffect(floatArrayOf(2.5f, 3.5f), 0f) else null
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
                    val isolated = hours.getOrNull(index - 1)?.temperature == null && hours.getOrNull(index + 1)?.temperature == null
                    if (isolated || (!past && index % step == 0)) {
                        canvas.drawCircle(x(index), y(value), if (isolated) 1.6f else 2.2f, dot)
                    }
                }
            }

            line(series.past, true)
            line(series.future, false)

            fun centeredRect(cx: Float, baseline: Float, textWidth: Float, textHeight: Float): RectF =
                RectF(cx - textWidth / 2f - 2f, baseline - textHeight, cx + textWidth / 2f + 2f, baseline + 2f)

            fun canPlace(rect: RectF): Boolean =
                placedLabels.none { RectF.intersects(it, rect) }

            fun placePointLabel(
                px: Float,
                py: Float,
                label: String,
                color: Int,
                bold: Boolean,
                preferAbove: Boolean,
                force: Boolean,
            ) {
                valuePaint.color = color
                valuePaint.typeface = Typeface.create("sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL)
                valuePaint.textAlign = Paint.Align.CENTER
                val w = valuePaint.measureText(label)
                val cx = px.coerceIn(left + w / 2f, width - 2f - w / 2f)
                val aboveBase = py - 5.5f
                val belowBase = py + valueSize + 2f
                val candidates = if (preferAbove) listOf(aboveBase, belowBase) else listOf(belowBase, aboveBase)
                val chosen = candidates.firstOrNull { base ->
                    base >= valueSize + 1f && base <= bottom + 1f && canPlace(centeredRect(cx, base, w, valueSize))
                } ?: if (force) candidates.first().coerceIn(valueSize + 1f, bottom + 1f) else return
                canvas.drawText(label, cx, chosen, valuePaint)
                placedLabels += centeredRect(cx, chosen, w, valueSize)
            }

            val high = series.highest
            val low = series.lowest?.takeIf { it.value != high?.value }
            val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
            if (high != null) {
                val hx = x(high.index)
                val hy = y(high.value)
                val highColor = context.getColor(R.color.widget_high)
                dotPaint.color = highColor
                canvas.drawCircle(hx, hy, 3.2f, dotPaint)
                placePointLabel(
                    hx, hy,
                    "最高 ${String.format(Locale.JAPAN, "%.1f°", high.value)}",
                    highColor, bold = true, preferAbove = true, force = true,
                )
            }
            if (low != null) {
                val lx = x(low.index)
                val ly = y(low.value)
                val lowColor = context.getColor(R.color.widget_low)
                dotPaint.color = lowColor
                canvas.drawCircle(lx, ly, 3.2f, dotPaint)
                placePointLabel(
                    lx, ly,
                    "最低 ${String.format(Locale.JAPAN, "%.1f°", low.value)}",
                    lowColor, bold = true, preferAbove = false, force = true,
                )
            }

            for (index in 0..24 step step) {
                if (index == high?.index || index == low?.index) continue
                val temp = series.future[index]?.temperature?.takeIf(Double::isFinite) ?: continue
                placePointLabel(
                    x(index), y(temp),
                    "${temp.roundToInt()}°",
                    textColor, bold = false, preferAbove = true, force = false,
                )
            }

            axisPaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            axisPaint.color = muted
            axisPaint.textAlign = Paint.Align.CENTER
            subPaint.textAlign = Paint.Align.CENTER
            val iconSize = minOf(14, (width - 30) / 9)
            for (index in 0..24 step step) {
                val sample = series.future[index]
                val middle = x(index)
                val timeLabel = "${series.start.plusHours(index.toLong()).hour}時"
                val timeW = axisPaint.measureText(timeLabel)
                val timeX = middle.coerceIn(left + timeW / 2f, width - 2f - timeW / 2f)
                canvas.drawText(timeLabel, timeX, bottom + 11f, axisPaint)
                if (!showIcons) continue
                val icon = widgetIcon(sample?.code ?: -1, sample?.daylight ?: true)
                val iconTop = bottom.roundToInt() + 13
                context.getDrawable(icon.image)?.apply {
                    val ix = middle.roundToInt() - iconSize / 2
                    setBounds(ix, iconTop, ix + iconSize, iconTop + iconSize)
                    draw(canvas)
                }
                var subBaseline = iconTop + iconSize + 10f
                if (showPop) {
                    formatHourProbability(sample?.precipitationProbability)?.let { popLabel ->
                        val popVal = sample?.precipitationProbability ?: 0
                        subPaint.color = if (popVal >= 50) rainColor else muted
                        val popW = subPaint.measureText(popLabel)
                        canvas.drawText(popLabel, middle.coerceIn(left + popW / 2f, width - 2f - popW / 2f), subBaseline, subPaint)
                    }
                    subBaseline += popRowH
                }
                if (showRain) {
                    formatHourRain(sample?.rain)?.let { rainLabel ->
                        subPaint.color = rainColor
                        val rainW = subPaint.measureText(rainLabel)
                        canvas.drawText(rainLabel, middle.coerceIn(left + rainW / 2f, width - 2f - rainW / 2f), subBaseline, subPaint)
                    }
                }
            }

            if (!showLegend) return@bitmap
            subPaint.color = muted
            subPaint.textAlign = Paint.Align.LEFT
            val legend = listOf("今後24時間" to accent, "過去24時間" to muted)
            val legendWidth = legend.sumOf { (subPaint.measureText(it.first) + 30).toDouble() }.toFloat() - 8
            var legendX = (width - legendWidth) / 2
            val legendY = height - 2f
            for ((label, color) in legend) {
                stroke.color = color
                stroke.strokeWidth = 1.6f
                stroke.pathEffect = if (label == "過去24時間") DashPathEffect(floatArrayOf(2f, 3f), 0f) else null
                canvas.drawLine(legendX, legendY - 3, legendX + 16f, legendY - 3, stroke)
                canvas.drawText(label, legendX + 20f, legendY, subPaint)
                legendX += subPaint.measureText(label) + 30f
            }
        }
    }

    fun rain(
        context: Context,
        widgetWidth: Int,
        period: List<Double?>,
        hasMap: Boolean,
        quality: Float = 1f,
        maxPixels: Int = DEFAULT_MAX_PIXELS,
    ): Bitmap {
        val width = (if (hasMap) (widgetWidth - 15) / 2 - 6 else widgetWidth - 16).coerceIn(90, 640)
        return bitmap(context, width, 47, maxPixels, quality) { canvas ->
            val text = textPaint(context.getColor(R.color.widget_muted), 10f)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            val names = listOf("−1h", "現在", "+1h", "+2h", "+3h")
            val left = 3f
            val span = width - left * 2
            val bandTop = 14f
            val bandBottom = if (hasMap) 30f else 33f
            val cell = span / period.size
            val anyWet = period.any { it != null && it >= 0.1 }
            val caption = when {
                period.all { it == null } -> "雨量データなし"
                anyWet && period.any { it == null } -> "雨量（一部欠測）"
                anyWet -> "雨量（濃いほど強い）"
                period.any { it == null } -> "一部の時間帯は欠測"
                else -> "雨なし"
            }
            canvas.drawText(caption, left, 10.5f, text)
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
                    paint.strokeWidth = 1.0f
                    canvas.drawLine(x + 1f, bandBottom - 2, x + cell - 1f, bandTop + 2, paint)
                }
            }
            paint.color = text.color
            paint.strokeWidth = 1.0f
            for ((index, label) in names.withIndex()) {
                val x = left + span * index / 4f
                canvas.drawLine(x, if (index == 1) bandTop else bandBottom, x, bandBottom + 3, paint)
                text.textAlign = when (index) {
                    0 -> Paint.Align.LEFT
                    4 -> Paint.Align.RIGHT
                    else -> Paint.Align.CENTER
                }
                canvas.drawText(label, x, 44.5f, text)
            }
        }
    }

    fun rainTimeline(
        context: Context,
        chartWidth: Int,
        chartHeight: Int,
        timeline: RainTimeline,
        quality: Float = 1f,
        maxPixels: Int = DEFAULT_MAX_PIXELS,
    ): Bitmap {
        val width = chartWidth.coerceAtLeast(128)
        val height = chartHeight.coerceAtLeast(19)
        return bitmap(context, width, height, maxPixels, quality) { canvas ->
            val muted = context.getColor(R.color.widget_muted)
            val labelSize = if (height >= 42) 10.5f else 9.5f
            val text = textPaint(muted, labelSize)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            val wet = context.getColor(R.color.widget_rain_medium)
            val grid = context.getColor(R.color.widget_grid)
            val maxRate = timeline.maxRainRate()
            val scale = rainTimelineScale(maxRate)
            val showYAxis = height >= 30
            val showHeader = height >= 36
            val top = if (showHeader) 12f else 2f
            val baseline = height - 13.5f
            val leftMargin = if (!showYAxis) 2f else maxOf(24f, text.measureText("${formatScaleTick(scale.top)}mm/h") + 5f)
            val available = (width - leftMargin - 4f).coerceAtLeast(60f)
            val divider = available * 0.39f
            fun position(minute: Int): Float = leftMargin + if (minute <= 120) divider * minute / 120f
                else divider + (available - divider) * (minute - 120) / 720f

            paint.color = grid
            paint.strokeWidth = 1.0f
            canvas.drawLine(leftMargin, baseline, width - 2f, baseline, paint)
            canvas.drawLine(position(120), top, position(120), baseline, paint)

            val ticksToDraw = if (!showYAxis) emptyList() else if (baseline - top >= 20f) scale.ticks else listOf(scale.top)
            text.textAlign = Paint.Align.RIGHT
            for (tick in ticksToDraw) {
                val ty = (baseline - (tick / scale.top).toFloat() * (baseline - top)).coerceIn(top, baseline)
                canvas.drawLine(leftMargin, ty, width - 2f, ty, paint)
                val label = if (tick == scale.top) "${formatScaleTick(tick)}mm/h" else formatScaleTick(tick)
                canvas.drawText(label, leftMargin - 3f, max(top + 8f, ty + 3.5f), text)
            }
            if (showHeader && maxRate != null && maxRate >= 0.05) {
                val boldText = textPaint(context.getColor(R.color.widget_text), labelSize, bold = true).apply {
                    textAlign = Paint.Align.RIGHT
                }
                canvas.drawText("最大 ${formatRainRate(maxRate)}", width - 2f, 9.5f, boldText)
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
                canvas.drawText("雨の予報なし", leftMargin + available / 2f, (top + baseline) / 2f + 3.5f, text)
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

    private fun textPaint(color: Int, size: Float, bold: Boolean = false) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color
        textSize = size
        typeface = Typeface.create("sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL)
    }

    private fun bitmap(
        context: Context,
        width: Int,
        height: Int,
        maxPixels: Int,
        quality: Float,
        draw: (Canvas) -> Unit,
    ): Bitmap {
        val scale = widgetBitmapScale(context.resources.displayMetrics.density, width, height, maxPixels, quality)
        val image = Bitmap.createBitmap(
            max(1, (width * scale).roundToInt()),
            max(1, (height * scale).roundToInt()),
            Bitmap.Config.ARGB_8888,
        )
        draw(Canvas(image).apply { scale(scale, scale) })
        return image
    }
}
