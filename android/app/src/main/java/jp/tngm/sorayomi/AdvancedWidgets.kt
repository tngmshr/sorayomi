package jp.tngm.sorayomi

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.util.SizeF
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import androidx.core.os.BundleCompat
import org.json.JSONObject
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt

class FourDayWidget : ForecastWidget()
class TemperatureWidget : ForecastWidget()
class RainWidget : ForecastWidget()
class SmallWeatherWidget : ForecastWidget()
class WideWeatherWidget : ForecastWidget()
class RainTimelineWidget : ForecastWidget()

abstract class ForecastWidget : AppWidgetProvider() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == AdvancedWidgets.REFRESH) {
            val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
            if (AdvancedWidgets.kindOf(context, id)?.receiver == javaClass && WidgetPlaces(context).place(id) != null) {
                WeatherWork.enqueueRefresh(context, id)
            }
            return
        }
        super.onReceive(context, intent)
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        synchronized(WeatherState.lock) {
            for (id in ids) AdvancedWidgets.render(context, id)
            WeatherWork.configure(context, refresh = javaClass == WeatherWidget::class.java)
        }
    }

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) {
        synchronized(WeatherState.lock) { AdvancedWidgets.render(context, id, resizedOptions = options) }
    }

    override fun onDeleted(context: Context, ids: IntArray) {
        synchronized(WeatherState.lock) {
            WidgetPlaces(context).remove(ids)
            WeatherWork.configure(context)
        }
    }

    override fun onDisabled(context: Context) {
        synchronized(WeatherState.lock) { WeatherWork.configure(context) }
    }

    override fun onRestored(context: Context, oldIds: IntArray, newIds: IntArray) {
        synchronized(WeatherState.lock) { WidgetPlaces(context).restore(oldIds, newIds) }
    }
}

internal enum class WidgetKind(val receiver: Class<out ForecastWidget>, val layout: Int, val tab: String) {
    BASIC(WeatherWidget::class.java, R.layout.weather_widget, "now"),
    FOUR_DAY(FourDayWidget::class.java, R.layout.widget_four_day, "week"),
    TEMPERATURE(TemperatureWidget::class.java, R.layout.widget_temperature, "now"),
    RAIN(RainWidget::class.java, R.layout.widget_rain, "radar"),
    SMALL(SmallWeatherWidget::class.java, R.layout.widget_small, "now"),
    WIDE(WideWeatherWidget::class.java, R.layout.widget_small_wide, "now"),
    RAIN_TIMELINE(RainTimelineWidget::class.java, R.layout.widget_rain_timeline, "radar");

    val isSmall get() = this == SMALL || this == WIDE
}

internal data class WidgetTarget(val id: Int, val kind: WidgetKind, val place: WeatherPlace)

internal object AdvancedWidgets {
    const val REFRESH = "jp.tngm.sorayomi.WIDGET_REFRESH"
    private val dayFormat = DateTimeFormatter.ofPattern("M/d（E）", Locale.JAPAN)
    private val updatedFormat = DateTimeFormatter.ofPattern("H:mm", Locale.JAPAN)

    fun kindOf(context: Context, id: Int): WidgetKind? {
        val provider = AppWidgetManager.getInstance(context).getAppWidgetInfo(id)?.provider ?: return null
        return WidgetKind.entries.firstOrNull { ComponentName(context, it.receiver) == provider }
    }

    private fun ids(context: Context, kind: WidgetKind): IntArray = AppWidgetManager.getInstance(context)
        .getAppWidgetIds(ComponentName(context, kind.receiver))

    fun hasWidgets(context: Context): Boolean = WidgetKind.entries.any { ids(context, it).isNotEmpty() }

    fun targets(context: Context): List<WidgetTarget> {
        val places = WidgetPlaces(context)
        return WidgetKind.entries.flatMap { kind -> ids(context, kind).asIterable().mapNotNull { id ->
            places.place(id)?.let { WidgetTarget(id, kind, it) }
        } }
    }

    fun renderAll(context: Context) {
        for (kind in WidgetKind.entries) for (id in ids(context, kind)) render(context, id)
    }

    fun saveForecast(state: WeatherState, place: WeatherPlace, requested: Long, forecast: NativeForecast) {
        val key = "advancedForecast:${place.key}"
        if (requested < state.prefs.getLong("$key:at", 0)) return
        state.prefs.edit().putString(key, forecast.data.toString()).putLong("$key:at", requested).apply()
    }

    fun render(context: Context, id: Int, failed: Boolean = false, resizedOptions: Bundle? = null) {
        val kind = kindOf(context, id) ?: return
        val places = WidgetPlaces(context)
        val place = places.place(id)
        val state = WeatherState(context)
        val weatherKey = place?.let { "advancedForecast:${it.key}" }
        val canReadOldForecast = kind == WidgetKind.BASIC && place != null && place.key == state.place?.key
        val payload = weatherKey?.let { state.prefs.getString(it, null) }
        val cached = payload ?: if (canReadOldForecast) state.prefs.getString("widgetForecast", null) else null
        val forecast = cached?.let { runCatching { NativeForecast(JSONObject(it)) }.getOrNull() }
        val updated = when {
            payload != null -> state.prefs.getLong("$weatherKey:at", 0)
            cached != null -> state.prefs.getLong("widgetAt", 0)
            else -> 0L
        }
        val now = Instant.now()
        val appearance = places.appearance(id)
        val original = context.resources.configuration
        val night = when (appearance.theme) {
            WidgetTheme.AUTO -> original.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
            WidgetTheme.DARK -> true
            WidgetTheme.LIGHT -> false
        }
        val themed = context.createConfigurationContext(Configuration(original).apply {
            val mode = if (night) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
            uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or mode
        })
        val warning = place?.let { state.widgetHasWarning(it, now.toEpochMilli()) } == true
        val mood = forecast?.takeIf { it.widgetWeatherKnown() }?.cat(now, warning)
        val updatedText = if (forecast != null && updated > 0) forecast.localTime(Instant.ofEpochMilli(updated)).format(updatedFormat) else ""
        val status = when {
            place == null -> "アプリで地点を登録してください"
            failed && forecast == null -> "天気を取得できませんでした"
            forecast == null -> "天気の更新を待っています"
            else -> null
        }
        val manager = AppWidgetManager.getInstance(context)
        val options = resizedOptions ?: manager.getAppWidgetOptions(id)
        val placeId = places.selection(id).orEmpty()
        val open = widgetAppIntent(context, id, kind.tab, placeId)
        val config = Intent(context, WidgetPlaceActivity::class.java).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
        val configure = PendingIntent.getActivity(context, id, config, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val refresh = Intent(context, kind.receiver).setAction(REFRESH).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
        val refreshIntent = PendingIntent.getBroadcast(context, id, refresh, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val text = themed.getColor(R.color.widget_text)
        val muted = themed.getColor(R.color.widget_muted)
        val background = when (appearance.opacity) {
            WidgetOpacity.CLEAR -> 0
            WidgetOpacity.HALF -> if (night) R.drawable.widget_background_dark_half else R.drawable.widget_background_light_half
            WidgetOpacity.SOLID -> if (night) R.drawable.widget_background_dark_solid else R.drawable.widget_background_light_solid
        }

        val chartDefault = when (kind) {
            WidgetKind.TEMPERATURE -> SizeF(290f, 154f)
            WidgetKind.RAIN_TIMELINE -> SizeF(280f, 96f)
            else -> null
        }

        fun layout(expanded: Boolean, chartSize: SizeF? = null): RemoteViews {
            val resource = if (kind.isSmall) {
                if (expanded) R.layout.widget_small_wide else R.layout.widget_small
            } else kind.layout
            val views = RemoteViews(context.packageName, resource)
            views.setInt(R.id.advanced_root, "setBackgroundResource", background)
            views.setOnClickPendingIntent(R.id.advanced_root, open)
            views.setViewVisibility(R.id.advanced_warning, if (warning) View.VISIBLE else View.GONE)
            views.setInt(R.id.advanced_warning, "setBackgroundColor", if (night) 0xFF55413C.toInt() else 0xFFFFE1B9.toInt())
            views.setTextColor(R.id.advanced_warning, if (night) 0xFFFFDCB3.toInt() else 0xFF75430A.toInt())
            views.setTextViewText(R.id.advanced_updated, updatedText.ifEmpty { "—" })
            val updateDescription = if (updatedText.isEmpty()) "更新時刻なし" else "最終更新 $updatedText"
            views.setTextColor(R.id.advanced_updated, muted)
            views.setContentDescription(R.id.advanced_updated, "$updateDescription。ウィジェットの設定を開く")
            views.setOnClickPendingIntent(R.id.advanced_updated, configure)
            if (!kind.isSmall || expanded) {
                views.setTextViewText(R.id.advanced_place, place?.name ?: context.getString(R.string.widget_choose_place))
                views.setTextColor(R.id.advanced_place, text)
            }
            views.setViewVisibility(R.id.advanced_refresh, if (place == null) View.GONE else View.VISIBLE)
            views.setInt(R.id.advanced_refresh, "setColorFilter", muted)
            views.setOnClickPendingIntent(R.id.advanced_refresh, refreshIntent)

            when (kind) {
                WidgetKind.BASIC -> renderBasic(views, forecast, mood.takeIf { state.showCat }, now, status, expanded, text, muted)
                WidgetKind.FOUR_DAY -> {
                    renderCat(views, mood.takeIf { state.showCat })
                    val column = if (expanded) R.layout.widget_day_column else R.layout.widget_day_column_compact
                    renderDays(themed, views, column, forecast?.widgetDays(now), status)
                }
                WidgetKind.TEMPERATURE -> {
                    views.setTextColor(R.id.advanced_current, text)
                    views.setTextColor(R.id.advanced_status, muted)
                    renderTemperature(themed, checkNotNull(chartSize), views, forecast, status)
                }
                WidgetKind.RAIN -> {
                    views.setTextColor(R.id.widget_weather_line, text)
                    views.setTextColor(R.id.widget_gsi_credit, muted)
                    renderRain(themed, options, views, place, forecast, mood, state.showCat, status, open, now)
                }
                WidgetKind.SMALL, WidgetKind.WIDE -> renderSmall(views, forecast, mood.takeIf { appearance.cat },
                    now, place, status, expanded, text, muted)
                WidgetKind.RAIN_TIMELINE -> {
                    views.setTextColor(R.id.advanced_status, text)
                    renderRainTimeline(themed, checkNotNull(chartSize), views, place?.name, forecast?.rainTimeline(now), status)
                }
            }
            return views
        }

        val minWidth = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, if (kind == WidgetKind.SMALL) 54 else 115)
        val minHeight = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 62)
        val expandedSize = when {
            kind.isSmall -> SizeF(112f, 48f)
            kind == WidgetKind.FOUR_DAY -> SizeF(220f, 78f)
            kind == WidgetKind.BASIC -> SizeF(130f, 82f)
            else -> null
        }
        val views = when {
            chartDefault != null -> chartViews(options, chartDefault) { layout(false, it) }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && expandedSize != null ->
                RemoteViews(mapOf(SizeF(1f, 1f) to layout(false), expandedSize to layout(true)))
            else -> layout(expandedSize != null && minWidth >= expandedSize.width && minHeight >= expandedSize.height)
        }
        manager.updateAppWidget(id, views)
    }

    private fun chartViews(options: Bundle, default: SizeF, create: (SizeF) -> RemoteViews): RemoteViews {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val sizes = BundleCompat.getParcelableArrayList(options, AppWidgetManager.OPTION_APPWIDGET_SIZES, SizeF::class.java)
                .orEmpty().filter { it.width > 0 && it.height > 0 }.distinct()
            if (sizes.size == 1) return create(sizes.single())
            // 端末の向きと折りたたみ状態で変わる実寸に対応する。
            if (sizes.isNotEmpty()) return RemoteViews(sizes.take(4).associateWith(create))
        }

        // 実寸一覧がないランチャーでは、幅が狭く高さが大きい方が縦向き。
        val minWidth = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH).takeIf { it > 0 } ?: default.width.toInt()
        val minHeight = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT).takeIf { it > 0 } ?: default.height.toInt()
        val maxWidth = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH).coerceAtLeast(minWidth)
        val maxHeight = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT).coerceAtLeast(minHeight)
        val portrait = SizeF(minWidth.toFloat(), maxHeight.toFloat())
        val landscape = SizeF(maxWidth.toFloat(), minHeight.toFloat())
        return if (portrait == landscape) create(portrait) else RemoteViews(create(landscape), create(portrait))
    }

    private fun renderBasic(views: RemoteViews, forecast: NativeForecast?, cat: WeatherCat?, now: Instant,
        status: String?, expanded: Boolean, text: Int, muted: Int) {
        views.setViewVisibility(R.id.widget_header, View.VISIBLE)
        views.setViewVisibility(R.id.widget_data, if (forecast == null) View.GONE else View.VISIBLE)
        views.setViewVisibility(R.id.advanced_status, if (forecast == null) View.VISIBLE else View.GONE)
        views.setTextViewText(R.id.advanced_status, status)
        views.setTextViewText(R.id.widget_current, forecast?.currentText())
        views.setTextViewText(R.id.widget_today, forecast?.todayText(now, remaining = true) ?: "今日の予報を取得できません")
        views.setViewVisibility(R.id.widget_hint, if (expanded) View.VISIBLE else View.GONE)
        views.setTextColor(R.id.advanced_status, text)
        views.setTextColor(R.id.widget_current, text)
        views.setTextColor(R.id.widget_today, text)
        views.setTextColor(R.id.widget_hint, muted)
        renderCat(views, cat)
    }

    private fun renderSmall(views: RemoteViews, forecast: NativeForecast?, cat: WeatherCat?, now: Instant,
        place: WeatherPlace?, status: String?, expanded: Boolean, text: Int, muted: Int) {
        val current = forecast?.smallWeather(now)
        val temperature = current?.temperature ?: "—"
        val probability = current?.probability ?: "—"
        views.setImageViewResource(R.id.widget_small_icon, widgetIcon(current?.code ?: -1, current?.daylight ?: true).image)
        views.setContentDescription(R.id.widget_small_icon, status ?: weatherName(current?.code ?: -1, current?.daylight == false))
        views.setTextViewText(R.id.widget_small_temp, temperature)
        views.setContentDescription(R.id.widget_small_temp, listOfNotNull(place?.name, "気温 $temperature").joinToString("、"))
        views.setTextViewText(R.id.widget_small_pop, if (expanded) "降水 $probability" else probability)
        views.setContentDescription(R.id.widget_small_pop, "今日これからの降水確率 $probability")
        views.setTextColor(R.id.widget_small_temp, text)
        views.setTextColor(R.id.widget_small_pop, muted)
        renderCat(views, cat)
    }

    private fun renderCat(views: RemoteViews, cat: WeatherCat?) {
        views.setViewVisibility(R.id.advanced_cat, if (cat == null) View.GONE else View.VISIBLE)
        if (cat != null) {
            views.setImageViewResource(R.id.advanced_cat, cat.image)
            views.setContentDescription(R.id.advanced_cat, cat.label)
        }
    }

    private fun renderDays(context: Context, views: RemoteViews, layout: Int, days: List<WidgetDay>?, status: String?) {
        views.setTextColor(R.id.advanced_status, context.getColor(R.color.widget_muted))
        views.setViewVisibility(R.id.advanced_status, if (status == null) View.GONE else View.VISIBLE)
        views.setTextViewText(R.id.advanced_status, status)
        views.setViewVisibility(R.id.widget_days, if (days == null) View.GONE else View.VISIBLE)
        views.removeAllViews(R.id.widget_days)
        for (day in days.orEmpty()) {
            val column = RemoteViews(context.packageName, layout)
            column.setTextColor(R.id.widget_day_date, context.getColor(R.color.widget_text))
            column.setTextColor(R.id.widget_day_high, context.getColor(R.color.widget_high))
            column.setTextColor(R.id.widget_day_low, context.getColor(R.color.widget_low))
            column.setTextColor(R.id.widget_day_probability, context.getColor(R.color.widget_muted))
            column.setTextViewText(R.id.widget_day_date, day.date.format(dayFormat))
            column.setImageViewResource(R.id.widget_day_icon, widgetIcon(day.code).image)
            column.setContentDescription(R.id.widget_day_icon, weatherName(day.code))
            fun degrees(value: Double) = if (value.isFinite()) "${value.roundToInt()}°" else "―"
            val high = degrees(day.high)
            val low = degrees(day.low)
            column.setTextViewText(R.id.widget_day_high, high)
            column.setTextViewText(R.id.widget_day_low, low)
            column.setContentDescription(R.id.widget_day_high, "最高 $high")
            column.setContentDescription(R.id.widget_day_low, "最低 $low")
            val rain = if (day.rain.isFinite()) "${day.rain.roundToInt()}%" else "―"
            column.setTextViewText(R.id.widget_day_probability, rain)
            column.setContentDescription(R.id.widget_day_probability, "降水確率 $rain")
            views.addView(R.id.widget_days, column)
        }
    }

    private fun renderTemperature(context: Context, size: SizeF, views: RemoteViews, forecast: NativeForecast?, status: String?) {
        val series = forecast?.widgetTime()?.let(forecast::widgetTemperatures)
        val hasData = series?.highest != null || series?.past?.any { it?.temperature != null } == true
        views.setTextViewText(R.id.advanced_current, forecast?.widgetCurrent() ?: "気温グラフ")
        views.setViewVisibility(R.id.advanced_status, if (hasData) View.GONE else View.VISIBLE)
        views.setTextViewText(R.id.advanced_status, status ?: "気温のデータがありません")
        views.setViewVisibility(R.id.widget_graph, if (hasData) View.VISIBLE else View.GONE)
        if (hasData) {
            views.setImageViewBitmap(R.id.widget_graph, WidgetGraphics.temperature(context, size, series))
            val range = listOfNotNull(series.highest?.let { "最高 ${it.value}℃" }, series.lowest?.let { "最低 ${it.value}℃" })
            views.setContentDescription(R.id.widget_graph, (listOf("気温、実線は今後24時間、点線は過去24時間") + range).joinToString("、"))
        }
    }

    private fun renderRain(context: Context, options: Bundle, views: RemoteViews, place: WeatherPlace?,
        forecast: NativeForecast?, mood: WeatherCat?, showCat: Boolean, status: String?, open: PendingIntent, now: Instant) {
        val period = forecast?.widgetTime()?.let(forecast::widgetRain)
        val radar = place?.let { WidgetRadar.cached(context, it) }
        val hasMap = radar != null
        views.setViewVisibility(R.id.widget_map_column, if (hasMap) View.VISIBLE else View.GONE)
        views.setViewVisibility(R.id.widget_rain_band, if (period == null) View.GONE else View.VISIBLE)
        val outlook = forecast?.rainTimeline(now)?.summary(hours = 3)
        views.setTextViewText(R.id.widget_weather_line, status ?: outlook ?: WidgetGraphics.weatherLine(mood))
        renderCat(views, if (showCat) mood else null)
        if (radar != null) {
            views.setImageViewBitmap(R.id.widget_map, radar)
            views.setOnClickPendingIntent(R.id.widget_map, open)
            views.setOnClickPendingIntent(R.id.widget_gsi_credit, WidgetRadar.creditIntent(context))
        }
        if (period != null) {
            views.setImageViewBitmap(R.id.widget_rain_band, WidgetGraphics.rain(context, options, period, hasMap))
            views.setContentDescription(R.id.widget_rain_band, when {
                period.all { it == null } -> "降水データなし"
                period.any { it != null && it > 0 } -> "1時間前から3時間後までの降水量、濃いほど強い降水"
                period.any { it == null } -> "取得した時間帯は降水なし。一部の時間帯はデータなし"
                else -> "1時間前から3時間後まで降水なし"
            })
        }
    }

    private fun renderRainTimeline(context: Context, size: SizeF, views: RemoteViews, placeName: String?,
        timeline: RainTimeline?, status: String?) {
        val message = status ?: timeline?.summary() ?: "降水データなし"
        val metrics = context.resources.displayMetrics
        val lineHeight = ceil(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, metrics) / metrics.density * 1.25f)
        val headerHeight = maxOf(20f, lineHeight) + 4f
        val summaryOnOwnLine = size.height - headerHeight - lineHeight >= 20f
        views.setViewVisibility(R.id.advanced_status, if (summaryOnOwnLine) View.VISIBLE else View.GONE)
        if (summaryOnOwnLine) views.setTextViewText(R.id.advanced_status, message)
        else views.setTextViewText(R.id.advanced_place, listOfNotNull(placeName, message).joinToString("　"))
        views.setViewVisibility(R.id.widget_rain_timeline, if (timeline == null) View.GONE else View.VISIBLE)
        if (timeline != null) {
            val graphWidth = (size.width - 14).roundToInt()
            val graphHeight = (size.height - headerHeight - if (summaryOnOwnLine) lineHeight else 0f).roundToInt()
            views.setImageViewBitmap(R.id.widget_rain_timeline, WidgetGraphics.rainTimeline(context, graphWidth, graphHeight, timeline))
            views.setContentDescription(R.id.widget_rain_timeline, "これから2時間とその先12時間の降水量。棒が高いほど強い降水、斜線は欠測")
        }
    }
}
