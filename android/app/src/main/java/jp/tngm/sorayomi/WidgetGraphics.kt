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

private fun dayIconRes(kind: DayIconKind): Int = when (kind) {
    DayIconKind.SUN -> R.drawable.day_sun
    DayIconKind.CLOUD -> R.drawable.day_cloud
    DayIconKind.RAIN -> R.drawable.day_rain
    DayIconKind.SNOW -> R.drawable.day_snow
    DayIconKind.STORM -> R.drawable.day_storm
    DayIconKind.MISSING -> R.drawable.widget_missing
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
            val snowFill = context.getColor(R.color.widget_snow_fill)
            val snowStroke = context.getColor(R.color.widget_snow_stroke)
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
            val hasRainOrSnow = (0..24 step step).any {
                formatHourRain(series.future[it]?.rain) != null || formatHourSnow(series.future[it]?.snow) != null
            }
            val showRain = showIcons && hasRainOrSnow && rem >= rainRowH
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

            // 降水（雨・雪）の棒を気温線より背面に描画。
            val maxBarH = (bottom - top) * 0.35f
            val barHalfW = maxOf(1.6f, (right - left) / 24f * 0.28f)
            val precipPaint = Paint(Paint.ANTI_ALIAS_FLAG)
            val precipStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 0.8f
                color = snowStroke
            }
            fun precipHeight(amount: Double): Float {
                if (amount <= 0.0 || !amount.isFinite()) return 0f
                val frac = (sqrt(minOf(amount, 20.0)) / sqrt(20.0)).toFloat()
                return maxOf(2.2f, frac * maxBarH)
            }
            for (index in 0..24) {
                val hour = series.future[index] ?: continue
                val rainAmt = hour.rain?.takeIf { it.isFinite() && it >= 0.05 } ?: 0.0
                val snowAmt = hour.snow?.takeIf { it.isFinite() && it >= 0.05 } ?: 0.0
                if (rainAmt <= 0.0 && snowAmt <= 0.0) continue
                val cx = x(index)
                val barLeft = (cx - barHalfW).coerceAtLeast(left)
                val barRight = (cx + barHalfW).coerceAtMost(right)
                if (barRight <= barLeft) continue
                var stackTop = bottom
                if (rainAmt > 0.0) {
                    val h = precipHeight(rainAmt).coerceAtMost(maxBarH)
                    precipPaint.color = rainColor
                    precipPaint.alpha = 115
                    canvas.drawRect(barLeft, stackTop - h, barRight, stackTop, precipPaint)
                    precipPaint.alpha = 255
                    stackTop -= h
                }
                if (snowAmt > 0.0 && stackTop > bottom - maxBarH) {
                    val h = precipHeight(snowAmt).coerceAtMost(stackTop - (bottom - maxBarH))
                    precipPaint.color = snowFill
                    precipPaint.alpha = 215
                    canvas.drawRect(barLeft, stackTop - h, barRight, stackTop, precipPaint)
                    canvas.drawRect(barLeft, stackTop - h, barRight, stackTop, precipStroke)
                    precipPaint.alpha = 255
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
                    val rainLabel = formatHourRain(sample?.rain)
                    val snowLabel = formatHourSnow(sample?.snow)
                    val label = rainLabel ?: snowLabel
                    if (label != null) {
                        subPaint.color = if (rainLabel != null) rainColor else snowStroke
                        val w = subPaint.measureText(label)
                        canvas.drawText(label, middle.coerceIn(left + w / 2f, width - 2f - w / 2f), subBaseline, subPaint)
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

    fun radarChart(
        context: Context,
        chartWidth: Int,
        chartHeight: Int,
        chart: RadarBarChart,
        quality: Float = 1f,
        maxPixels: Int = DEFAULT_MAX_PIXELS,
    ): Bitmap {
        val width = chartWidth.coerceAtLeast(96)
        val height = chartHeight.coerceAtLeast(36)
        return bitmap(context, width, height, maxPixels, quality) { canvas ->
            val textColor = context.getColor(R.color.widget_text)
            val muted = context.getColor(R.color.widget_muted)
            val rainColor = context.getColor(R.color.widget_rain_medium)
            val snowFill = context.getColor(R.color.widget_snow_fill)
            val snowStroke = context.getColor(R.color.widget_snow_stroke)
            val gridColor = context.getColor(R.color.widget_grid)

            val axisFont = 11f
            val axisPaint = textPaint(muted, axisFont)
            val refPaint = textPaint(muted, 9f)
            val popPaint = textPaint(muted, 9.5f).apply { textAlign = Paint.Align.CENTER }
            val snowMarkPaint = textPaint(snowStroke, 8.5f).apply { textAlign = Paint.Align.CENTER }
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)
            val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 0.9f
            }

            val top = 11f
            val axisSpace = 16f
            val bottom = (height - axisSpace).coerceAtLeast(top + 18f)
            val plotH = bottom - top
            val left = 4f
            val right = width - 4f
            val span = (right - left).coerceAtLeast(40f)
            fun x(minute: Int): Float = left + span * (minute + 60f) / 240f
            fun yForRate(rate: Double): Float = bottom - radarBarHeightFraction(rate) * plotH

            // 1 / 10 / 20 mm/h の薄い点線と分かりやすい区分ラベル。
            val thresholds = listOf(
                1.0 to "1 弱い",
                10.0 to "10 やや強い",
                20.0 to "20 強い",
            )
            linePaint.color = gridColor
            linePaint.pathEffect = DashPathEffect(floatArrayOf(2.5f, 2.5f), 0f)
            refPaint.textAlign = Paint.Align.LEFT
            // 数字まで入れると現在の縦線に重なる幅では、言葉だけにする。
            val wordsOnly = thresholds.any { left + 1f + refPaint.measureText(it.second) > x(0) - 2f }
            for ((rate, fullLabel) in thresholds) {
                val label = if (wordsOnly) fullLabel.substringAfter(' ') else fullLabel
                val ty = yForRate(rate)
                if (ty < top + 2f || ty > bottom - 4f) continue
                canvas.drawLine(left, ty, right, ty, linePaint)
                if (plotH >= 32f) {
                    canvas.drawText(label, left + 1f, ty - 2f, refPaint)
                }
            }
            linePaint.pathEffect = null

            // 基線と現在時刻の縦線
            linePaint.color = gridColor
            linePaint.strokeWidth = 1.0f
            canvas.drawLine(left, bottom, right, bottom, linePaint)
            val nowX = x(0)
            linePaint.color = textColor
            linePaint.alpha = 170
            linePaint.strokeWidth = 1.3f
            canvas.drawLine(nowX, top - 2f, nowX, bottom, linePaint)
            linePaint.alpha = 255

            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 0.9f
            }
            var lastSnowMarkX = -100f
            var anyPrecip = false

            for (bar in chart.bars) {
                val bx0 = x(bar.startMinute)
                val bx1 = x(bar.endMinute)
                val gap = minOf(1.2f, (bx1 - bx0) * 0.12f)
                val l = bx0 + gap
                val r = (bx1 - gap).coerceAtLeast(l + 0.8f)
                val rain = bar.rainRate?.takeIf { it.isFinite() && it >= 0.05 } ?: 0.0
                val snow = bar.snowRate?.takeIf { it.isFinite() && it >= 0.05 } ?: 0.0
                val total = rain + snow
                if (bar.rainRate == null && bar.snowRate == null) {
                    paint.color = muted
                    paint.alpha = if (bar.past) 70 else 110
                    paint.strokeWidth = 0.9f
                    canvas.drawLine(l, bottom - 1f, r, bottom - 4f, paint)
                    paint.alpha = 255
                    continue
                }
                if (total <= 0.0) continue
                anyPrecip = true

                val totalHeight = maxOf(3f, radarBarHeightFraction(total) * plotH).coerceAtMost(plotH)
                val alpha = if (bar.past) 105 else 255
                var stackTop = bottom
                if (rain > 0.0) {
                    val rainH = if (snow > 0.0) totalHeight * (rain / total).toFloat() else totalHeight
                    paint.color = rainColor
                    paint.alpha = alpha
                    canvas.drawRect(l, stackTop - rainH, r, stackTop, paint)
                    stackTop -= rainH
                }
                if (snow > 0.0) {
                    val snowH = if (rain > 0.0) (totalHeight - (bottom - stackTop)).coerceAtLeast(1.5f) else totalHeight
                    paint.color = snowFill
                    paint.alpha = alpha
                    canvas.drawRect(l, stackTop - snowH, r, stackTop, paint)
                    borderPaint.color = snowStroke
                    borderPaint.alpha = alpha
                    canvas.drawRect(l, stackTop - snowH, r, stackTop, borderPaint)
                    stackTop -= snowH
                    val cx = (l + r) / 2f
                    if (cx - lastSnowMarkX >= 11f && stackTop >= top + 7f) {
                        snowMarkPaint.alpha = alpha
                        canvas.drawText("❄", cx, stackTop - 1.5f, snowMarkPaint)
                        lastSnowMarkX = cx
                    }
                }
                paint.alpha = 255
                borderPaint.alpha = 255
            }

            // +1, +2, +3 の軸上に降水確率を小さく表示（棒と重ならない場合）。
            for (h in 1..3) {
                val pop = chart.hourlyPop[h] ?: continue
                val minute = h * 60
                val px = x(minute)
                val nearby = chart.bars.filter { it.endMinute > minute - 20 && it.startMinute < minute + 20 }
                // 雪の棒の上には❄が付くので、その分だけ上に逃がす。
                val snowMarkH = if (nearby.any { (it.snowRate ?: 0.0) >= 0.05 }) 9f else 0f
                val overlapMaxH = snowMarkH + (nearby
                    .maxOfOrNull {
                        val total = (it.rainRate ?: 0.0) + (it.snowRate ?: 0.0)
                        if (total >= 0.05) maxOf(3f, radarBarHeightFraction(total) * plotH) else 0f
                    } ?: 0f)
                if (!anyPrecip || overlapMaxH <= plotH - 13f) {
                    val popLabel = "$pop%"
                    val popW = popPaint.measureText(popLabel)
                    val safeX = px.coerceIn(left + popW / 2f, right - popW / 2f)
                    val baseY = (bottom - overlapMaxH - 3f).coerceAtLeast(top + 8f)
                    popPaint.color = if (pop >= 50) rainColor else muted
                    canvas.drawText(popLabel, safeX, baseY, popPaint)
                }
            }

            // 横軸ラベルと小さな点の目盛り
            val compactLabels = width < 175
            val ticks = listOf(
                -60 to (if (compactLabels) "−1h" else "−1時間"),
                0 to "現在",
                60 to "+1",
                120 to "+2",
                180 to (if (compactLabels) "+3h" else "+3時間"),
            )
            paint.color = muted
            ticks.forEachIndexed { index, (minute, label) ->
                val tx = x(minute)
                paint.color = if (minute == 0) textColor else muted
                canvas.drawCircle(tx, bottom, if (minute == 0) 2.0f else 1.4f, paint)
                axisPaint.color = if (minute == 0) textColor else muted
                axisPaint.typeface = Typeface.create("sans-serif", if (minute == 0) Typeface.BOLD else Typeface.NORMAL)
                axisPaint.textAlign = when (index) {
                    0 -> Paint.Align.LEFT
                    ticks.lastIndex -> Paint.Align.RIGHT
                    else -> Paint.Align.CENTER
                }
                canvas.drawText(label, tx, height - 2.5f, axisPaint)
            }
        }
    }

    fun dayWeatherIcon(
        context: Context,
        iconDp: Int,
        plan: DayIconPlan,
        quality: Float = 1f,
        maxPixels: Int = DEFAULT_MAX_PIXELS,
    ): Bitmap {
        val size = iconDp.coerceIn(24, 96)
        return bitmap(context, size, size, maxPixels, quality) { canvas ->
            fun drawIcon(kind: DayIconKind, left: Float, top: Float, iconSize: Float) {
                val drawable = context.getDrawable(dayIconRes(kind)) ?: return
                drawable.setBounds(
                    left.roundToInt(),
                    top.roundToInt(),
                    (left + iconSize).roundToInt(),
                    (top + iconSize).roundToInt(),
                )
                drawable.draw(canvas)
            }

            val s = size.toFloat()
            val sub = plan.sub
            when {
                sub == null || plan.join == null -> {
                    val m = s * 0.88f
                    val offset = (s - m) / 2f
                    drawIcon(plan.main, offset, offset, m)
                }
                plan.join == "のち" -> {
                    val part = s * 0.54f
                    drawIcon(plan.main, s * 0.02f, s * 0.02f, part)
                    drawIcon(sub, s - part - s * 0.02f, s - part - s * 0.02f, part)
                    // 小さな灰色の三角矢印（右下向き）
                    val ax = s * 0.50f
                    val ay = s * 0.50f
                    val d = s * 0.10f
                    val arrow = Path().apply {
                        moveTo(ax + d, ay + d)
                        lineTo(ax - d * 0.7f, ay + d * 0.35f)
                        lineTo(ax + d * 0.35f, ay - d * 0.7f)
                        close()
                    }
                    val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = context.getColor(R.color.widget_muted)
                        style = Paint.Style.FILL
                    }
                    canvas.drawPath(arrow, arrowPaint)
                }
                else -> {
                    // 時々・一時: 主を大きく左上、従を6割の大きさで右下に重ねる。
                    val mainSize = s * 0.76f
                    val subSize = mainSize * 0.60f
                    drawIcon(plan.main, s * 0.01f, s * 0.01f, mainSize)
                    drawIcon(sub, s - subSize - s * 0.01f, s - subSize - s * 0.01f, subSize)
                }
            }
            if (plan.extraStorm) {
                val stormSize = s * 0.42f
                drawIcon(DayIconKind.STORM, s - stormSize - s * 0.01f, s - stormSize - s * 0.01f, stormSize)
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
            val snowFill = context.getColor(R.color.widget_snow_fill)
            val snowStroke = context.getColor(R.color.widget_snow_stroke)
            val snowMarkPaint = textPaint(snowStroke, 8.5f).apply { textAlign = Paint.Align.CENTER }
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 0.85f
                color = snowStroke
            }
            val grid = context.getColor(R.color.widget_grid)
            val maxRate = timeline.maxPrecipitationRate()
            val allKnown = timeline.bars.all { it.rate != null } && timeline.snow.all { it.rate != null }
            val isDry = maxRate != null && maxRate < 0.05 && allKnown
            val scale = rainTimelineScale(maxRate)
            // 雨は mm、雪は cm。単位の違う量を1つの「最大」にまとめて見せない。
            val maxRain = timeline.bars.mapNotNull { it.rate }.maxOrNull()?.takeIf { it >= 0.05 }
            val maxSnow = timeline.snow.mapNotNull { it.rate }.maxOrNull()?.takeIf { it >= 0.05 }
            val scaleUnit = if (maxSnow == null) "mm/h" else if (maxRain == null) "cm/h" else ""
            val showYAxis = height >= 30 && !isDry
            val showHeader = height >= 36 && !isDry
            val top = if (showHeader) 12f else 2f
            val baseline = height - 13.5f
            val leftMargin = if (!showYAxis) 2f else maxOf(24f, text.measureText("${formatScaleTick(scale.top)}$scaleUnit") + 5f)
            val available = (width - leftMargin - 4f).coerceAtLeast(60f)
            val divider = available * 0.39f
            fun position(minute: Int): Float = leftMargin + if (minute <= 120) divider * minute / 120f
                else divider + (available - divider) * (minute - 120) / 720f

            paint.color = grid
            paint.strokeWidth = 1.0f
            canvas.drawLine(leftMargin, baseline, width - 2f, baseline, paint)

            if (isDry) {
                if (baseline - top >= 14f) {
                    val maxPop = timeline.maxProbability
                    val message = if (maxPop != null && maxPop >= 50) {
                        "雨量・雪量の予報は0"
                    } else {
                        "雨・雪の予報なし"
                    }
                    text.textAlign = Paint.Align.CENTER
                    canvas.drawText(message, leftMargin + available / 2f, (top + baseline) / 2f + 3.5f, text)
                }
            } else {
                canvas.drawLine(position(120), top, position(120), baseline, paint)
                val ticksToDraw = if (!showYAxis) emptyList() else if (baseline - top >= 20f) scale.ticks else listOf(scale.top)
                text.textAlign = Paint.Align.RIGHT
                for (tick in ticksToDraw) {
                    val ty = (baseline - (tick / scale.top).toFloat() * (baseline - top)).coerceIn(top, baseline)
                    canvas.drawLine(leftMargin, ty, width - 2f, ty, paint)
                    val label = if (tick == scale.top) "${formatScaleTick(tick)}$scaleUnit" else formatScaleTick(tick)
                    canvas.drawText(label, leftMargin - 3f, max(top + 8f, ty + 3.5f), text)
                }
                val peaks = listOfNotNull(
                    maxRain?.let { if (maxSnow == null) formatRainRate(it) else "雨${formatRainRate(it)}" },
                    maxSnow?.let { "雪${formatScaleTick(it)}cm/h" },
                )
                if (showHeader && peaks.isNotEmpty()) {
                    val boldText = textPaint(context.getColor(R.color.widget_text), labelSize, bold = true).apply {
                        textAlign = Paint.Align.RIGHT
                    }
                    canvas.drawText("最大 ${peaks.joinToString("・")}", width - 2f, 9.5f, boldText)
                }

                var lastSnowMarkX = -100f
                val maxBarH = (baseline - top).coerceAtLeast(1f)
                for (bar in timeline.bars) {
                    val start = position(bar.start)
                    val end = position(bar.end)
                    val gap = minOf(1f, (end - start) / 5f)
                    val l = start + gap
                    val r = (end - gap).coerceAtLeast(l + 0.6f)
                    val rainAmt = bar.rate
                    val snowAmt = timeline.snow
                        .filter { it.start < bar.end && it.end > bar.start }
                        .mapNotNull { it.rate }
                        .maxOrNull()
                    if (rainAmt == null && snowAmt == null) {
                        paint.color = muted
                        canvas.drawLine(l, baseline - 1f, r, baseline - 5f, paint)
                        continue
                    }
                    val rainVal = rainAmt?.takeIf { it > 0 } ?: 0.0
                    val snowVal = snowAmt?.takeIf { it > 0 } ?: 0.0
                    val total = rainVal + snowVal
                    if (total <= 0.0) continue

                    val totalHeight = maxOf(2f, minOf(1.0, total / scale.top).toFloat() * maxBarH)
                    var stackTop = baseline
                    if (rainVal > 0.0) {
                        val rainH = if (snowVal > 0.0) totalHeight * (rainVal / total).toFloat() else totalHeight
                        paint.color = wet
                        canvas.drawRect(l, stackTop - rainH, r, stackTop, paint)
                        stackTop -= rainH
                    }
                    if (snowVal > 0.0) {
                        val snowH = if (rainVal > 0.0) (totalHeight - (baseline - stackTop)).coerceAtLeast(1.5f) else totalHeight
                        paint.color = snowFill
                        canvas.drawRect(l, stackTop - snowH, r, stackTop, paint)
                        canvas.drawRect(l, stackTop - snowH, r, stackTop, borderPaint)
                        stackTop -= snowH
                        val cx = (l + r) / 2f
                        if (cx - lastSnowMarkX >= 11f && stackTop >= top + 7f) {
                            canvas.drawText("❄", cx, stackTop - 1.5f, snowMarkPaint)
                            lastSnowMarkX = cx
                        }
                    }
                }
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
