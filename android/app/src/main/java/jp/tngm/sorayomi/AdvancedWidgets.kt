package jp.tngm.sorayomi

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import org.json.JSONObject
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

class FourDayWidget : ForecastWidget()
class TemperatureWidget : ForecastWidget()
class RainWidget : ForecastWidget()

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
            WeatherWork.configure(context)
        }
    }

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) {
        synchronized(WeatherState.lock) { AdvancedWidgets.render(context, id) }
    }

    override fun onDeleted(context: Context, ids: IntArray) {
        synchronized(WeatherState.lock) {
            WidgetPlaces(context).remove(ids)
            WeatherWork.configure(context)
        }
    }

    override fun onRestored(context: Context, oldIds: IntArray, newIds: IntArray) {
        synchronized(WeatherState.lock) { WidgetPlaces(context).restore(oldIds, newIds) }
    }
}

internal enum class WidgetKind(val receiver: Class<out ForecastWidget>, val layout: Int) {
    FOUR_DAY(FourDayWidget::class.java, R.layout.widget_four_day),
    TEMPERATURE(TemperatureWidget::class.java, R.layout.widget_temperature),
    RAIN(RainWidget::class.java, R.layout.widget_rain),
}

internal data class WidgetTarget(val id: Int, val kind: WidgetKind, val place: WeatherPlace)

internal object AdvancedWidgets {
    const val REFRESH = "jp.tngm.sorayomi.WIDGET_REFRESH"
    private val dayFormat = DateTimeFormatter.ofPattern("M/d（E）", Locale.JAPAN)

    fun kindOf(context: Context, id: Int): WidgetKind? {
        val provider = AppWidgetManager.getInstance(context).getAppWidgetInfo(id)?.provider ?: return null
        return WidgetKind.entries.firstOrNull { ComponentName(context, it.receiver) == provider }
    }

    private fun ids(context: Context, kind: WidgetKind): IntArray = AppWidgetManager.getInstance(context)
        .getAppWidgetIds(ComponentName(context, kind.receiver))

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

    fun render(context: Context, id: Int, failed: Boolean = false) {
        val kind = kindOf(context, id) ?: return
        val places = WidgetPlaces(context)
        if (places.selection(id) == null) return
        val place = places.place(id)
        val state = WeatherState(context)
        val forecast = place?.let {
            state.prefs.getString("advancedForecast:${it.key}", null)?.let { payload ->
                runCatching { NativeForecast(JSONObject(payload)) }.getOrNull()
            }
        }
        val now = Instant.now()
        val views = RemoteViews(context.packageName, kind.layout)
        views.setTextViewText(R.id.advanced_place, place?.name ?: context.getString(R.string.widget_choose_place))
        views.setOnClickPendingIntent(R.id.advanced_root, weatherAppIntent(context))
        views.setViewVisibility(R.id.advanced_refresh, if (place == null) View.GONE else View.VISIBLE)
        val refresh = Intent(context, kind.receiver).setAction(REFRESH).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
        views.setOnClickPendingIntent(R.id.advanced_refresh, PendingIntent.getBroadcast(context, id, refresh,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
        val status = when {
            place == null -> "アプリで地点を登録してください"
            failed && forecast == null -> "天気を取得できませんでした"
            forecast == null -> "天気の更新を待っています"
            else -> null
        }
        val manager = AppWidgetManager.getInstance(context)
        val options = manager.getAppWidgetOptions(id)
        val mood = if (forecast?.widgetWeatherKnown() == true) {
            forecast.cat(now, state.widgetHasWarning(place))
        } else null
        when (kind) {
            WidgetKind.FOUR_DAY -> {
                renderCat(views, if (state.showCat) mood else null)
                val column = if (options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 76) < 76)
                    R.layout.widget_day_column_compact else R.layout.widget_day_column
                renderDays(context, views, column, forecast?.widgetDays(now), status)
            }
            WidgetKind.TEMPERATURE -> renderTemperature(context, options, views, forecast, status)
            WidgetKind.RAIN -> renderRain(context, options, views, place, forecast, mood, state.showCat, status)
        }
        manager.updateAppWidget(id, views)
    }

    private fun renderCat(views: RemoteViews, cat: WeatherCat?) {
        views.setViewVisibility(R.id.advanced_cat, if (cat == null) View.GONE else View.VISIBLE)
        if (cat != null) {
            views.setImageViewResource(R.id.advanced_cat, cat.image)
            views.setContentDescription(R.id.advanced_cat, cat.label)
        }
    }

    private fun renderDays(context: Context, views: RemoteViews, layout: Int, days: List<WidgetDay>?, status: String?) {
        views.setViewVisibility(R.id.advanced_status, if (status == null) View.GONE else View.VISIBLE)
        views.setTextViewText(R.id.advanced_status, status)
        views.setViewVisibility(R.id.widget_days, if (days == null) View.GONE else View.VISIBLE)
        views.removeAllViews(R.id.widget_days)
        for (day in days.orEmpty()) {
            val column = RemoteViews(context.packageName, layout)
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

    private fun renderTemperature(context: Context, options: Bundle, views: RemoteViews, forecast: NativeForecast?, status: String?) {
        val series = forecast?.widgetTime()?.let(forecast::widgetTemperatures)
        val hasData = series?.highest != null || series?.past?.any { it?.temperature != null } == true
        views.setTextViewText(R.id.advanced_current, forecast?.widgetCurrent() ?: "気温グラフ")
        views.setViewVisibility(R.id.advanced_status, if (hasData) View.GONE else View.VISIBLE)
        views.setTextViewText(R.id.advanced_status, status ?: "気温のデータがありません")
        views.setViewVisibility(R.id.widget_graph, if (hasData) View.VISIBLE else View.GONE)
        if (hasData) {
            views.setImageViewBitmap(R.id.widget_graph, WidgetGraphics.temperature(context, options, series))
            val range = listOfNotNull(series.highest?.let { "最高 ${it.value}℃" }, series.lowest?.let { "最低 ${it.value}℃" })
            views.setContentDescription(R.id.widget_graph, (listOf("気温、実線は今後24時間、点線は過去24時間") + range).joinToString("、"))
        }
    }

    private fun renderRain(context: Context, options: Bundle, views: RemoteViews, place: WeatherPlace?,
        forecast: NativeForecast?, mood: WeatherCat?, showCat: Boolean, status: String?) {
        val period = forecast?.widgetTime()?.let(forecast::widgetRain)
        val radar = place?.let { WidgetRadar.cached(context, it) }
        val hasMap = radar != null
        views.setViewVisibility(R.id.widget_map_column, if (hasMap) View.VISIBLE else View.GONE)
        views.setViewVisibility(R.id.widget_rain_band, if (period == null) View.GONE else View.VISIBLE)
        views.setTextViewText(R.id.widget_weather_line, status ?: WidgetGraphics.weatherLine(mood))
        renderCat(views, if (showCat) mood else null)
        if (radar != null) {
            views.setImageViewBitmap(R.id.widget_map, radar)
            views.setOnClickPendingIntent(R.id.widget_map, weatherAppIntent(context))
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
}
