package jp.tngm.sorayomi

import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import org.json.JSONObject
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale

class WeatherWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        synchronized(WeatherState.lock) {
            render(context)
            WeatherWork.configure(context, refresh = true)
        }
    }

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) {
        synchronized(WeatherState.lock) { render(context) }
    }

    override fun onDisabled(context: Context) {
        synchronized(WeatherState.lock) { WeatherWork.configure(context) }
    }

    companion object {
        private val updatedFormat = DateTimeFormatter.ofPattern("M/d H:mm", Locale.JAPAN)

        internal fun hasWidgets(context: Context): Boolean = widgetIds(context).isNotEmpty()

        internal fun render(context: Context, failed: Boolean = false) {
            val manager = AppWidgetManager.getInstance(context)
            val ids = widgetIds(context)
            if (ids.isEmpty()) return
            val state = WeatherState(context)
            val place = state.place
            val updated = Instant.ofEpochMilli(state.prefs.getLong("widgetAt", 0))
            val forecast = state.prefs.getString("widgetForecast", null)?.let {
                runCatching { NativeForecast(JSONObject(it)) }.getOrNull()
            }
            val now = Instant.now()
            val today = runCatching { forecast?.todayText(now, remaining = true) }.getOrNull()
            val cat = if (state.showCat && place != null && forecast != null) {
                runCatching { forecast.cat(now, state.widgetHasWarning(place, now.toEpochMilli())) }.getOrNull()
            } else null
            for (id in ids) {
                val expanded = manager.getAppWidgetOptions(id).getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT) >= 95
                val views = RemoteViews(context.packageName, R.layout.weather_widget)
                val hasData = place != null && forecast != null
                views.setViewVisibility(R.id.widget_header, if (place != null) View.VISIBLE else View.GONE)
                views.setViewVisibility(R.id.widget_data, if (hasData) View.VISIBLE else View.GONE)
                views.setViewVisibility(R.id.widget_cat, if (cat != null) View.VISIBLE else View.GONE)
                if (cat != null) {
                    views.setImageViewResource(R.id.widget_cat, cat.image)
                    views.setContentDescription(R.id.widget_cat, cat.label)
                }
                views.setViewVisibility(R.id.widget_status, if (hasData) View.GONE else View.VISIBLE)
                views.setTextViewText(R.id.widget_place, place?.name)
                if (hasData) {
                    views.setTextViewText(R.id.widget_current, forecast.currentText())
                    views.setTextViewText(R.id.widget_today, today ?: "今日の予報を取得できません")
                    views.setTextViewText(R.id.widget_updated, "${forecast.localTime(updated).format(updatedFormat)} 更新")
                    views.setViewVisibility(R.id.widget_hint, if (expanded) View.VISIBLE else View.GONE)
                } else {
                    views.setTextViewText(R.id.widget_updated, "")
                    views.setTextViewText(R.id.widget_status, when {
                        place == null -> "アプリを開いて地点を選んでください"
                        failed -> "天気を取得できませんでした"
                        else -> "天気の更新を待っています"
                    })
                }
                views.setOnClickPendingIntent(R.id.widget_root, weatherAppIntent(context))
                manager.updateAppWidget(id, views)
            }
        }

        private fun widgetIds(context: Context): IntArray =
            AppWidgetManager.getInstance(context).getAppWidgetIds(ComponentName(context, WeatherWidget::class.java))
    }
}
