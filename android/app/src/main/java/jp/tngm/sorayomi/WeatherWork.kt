package jp.tngm.sorayomi

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import org.json.JSONObject
import java.time.Instant
import java.time.ZonedDateTime
import java.util.concurrent.TimeUnit

private const val MORNING_WINDOW_HOURS = 3L

internal object WeatherWork {
    private const val PERIODIC = "weather-periodic"
    private const val IMMEDIATE = "weather-immediate"
    private const val MORNING = "weather-morning"
    const val MORNING_ONLY = "morning-only"
    const val WIDGET_ID = "widget-id"
    private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    fun configure(context: Context, refresh: Boolean = false) {
        val state = WeatherState(context)
        val manager = WorkManager.getInstance(context)
        val settings = state.settings
        val hasPlace = state.place != null
        if ((hasPlace && settings.enabled) || AdvancedWidgets.targets(context).isNotEmpty()) {
            manager.enqueueUniquePeriodicWork(PERIODIC, ExistingPeriodicWorkPolicy.KEEP,
                PeriodicWorkRequestBuilder<WeatherWorker>(30, TimeUnit.MINUTES)
                    .setInitialDelay(30, TimeUnit.MINUTES).setConstraints(online).build())
            if (refresh) enqueueRefresh(context)
        } else {
            manager.cancelUniqueWork(PERIODIC)
            manager.cancelUniqueWork(IMMEDIATE)
        }
        if (hasPlace && settings.morning) scheduleMorning(context, state, afterRun = false)
        else manager.cancelUniqueWork(MORNING)
    }

    fun enqueueRefresh(context: Context, widgetId: Int? = null) {
        val request = OneTimeWorkRequestBuilder<WeatherWorker>().setConstraints(online)
        if (widgetId != null) request.setInputData(workDataOf(WIDGET_ID to widgetId))
        val name = if (widgetId == null) IMMEDIATE else "$IMMEDIATE:$widgetId"
        WorkManager.getInstance(context).enqueueUniqueWork(name, ExistingWorkPolicy.REPLACE, request.build())
    }

    fun scheduleMorning(context: Context, state: WeatherState, afterRun: Boolean) {
        val now = ZonedDateTime.now()
        val today = now.toLocalDate()
        val time = state.settings.morningTime
        val todayTarget = today.atTime(time).atZone(now.zone)
        val sent = state.prefs.getString("morningDate", null) == today.toString()
        val target = if (sent || now >= todayTarget.plusHours(MORNING_WINDOW_HOURS) || (afterRun && now >= todayTarget))
            today.plusDays(1).atTime(time).atZone(now.zone) else todayTarget
        val request = PeriodicWorkRequestBuilder<WeatherWorker>(1, TimeUnit.DAYS)
            .setInputData(workDataOf(MORNING_ONLY to true))
            .setConstraints(online)
            .setNextScheduleTimeOverride(target.toInstant().toEpochMilli())
            .build()
        WorkManager.getInstance(context).enqueueUniquePeriodicWork(MORNING, ExistingPeriodicWorkPolicy.UPDATE, request)
    }
}

internal object WeatherNotifications {
    const val WARNINGS = "warnings"
    const val RAIN = "rain"
    const val MORNING = "morning"
    const val UMBRELLA = "umbrella"

    fun createChannels(context: Context) {
        context.getSystemService(NotificationManager::class.java).createNotificationChannels(listOf(
            NotificationChannel(WARNINGS, "警報・注意報", NotificationManager.IMPORTANCE_HIGH),
            NotificationChannel(RAIN, "1時間以内に雨", NotificationManager.IMPORTANCE_DEFAULT),
            NotificationChannel(MORNING, "朝の天気", NotificationManager.IMPORTANCE_DEFAULT),
            NotificationChannel(UMBRELLA, "明日は傘が必要", NotificationManager.IMPORTANCE_DEFAULT),
        ))
    }

    fun allowed(context: Context, channel: String): Boolean {
        val manager = context.getSystemService(NotificationManager::class.java)
        return manager.areNotificationsEnabled() && manager.getNotificationChannel(channel)?.let {
            it.importance != NotificationManager.IMPORTANCE_NONE
        } == true
    }

    fun send(context: Context, channel: String, id: Int, title: String, text: String): Boolean {
        if (!allowed(context, channel)) return false
        val notification = Notification.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_weather_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(weatherAppIntent(context))
            .setAutoCancel(true)
            .build()
        return try {
            context.getSystemService(NotificationManager::class.java).notify(id, notification)
            true
        } catch (_: SecurityException) {
            false
        }
    }
}

internal fun weatherAppIntent(context: Context): PendingIntent =
    PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

internal const val WIDGET_TAB = "jp.tngm.sorayomi.WIDGET_TAB"
internal const val WIDGET_PLACE = "jp.tngm.sorayomi.WIDGET_PLACE"

internal fun widgetAppIntent(context: Context, id: Int, tab: String, place: String): PendingIntent =
    PendingIntent.getActivity(context, id, Intent(context, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        .putExtra(WIDGET_TAB, tab).putExtra(WIDGET_PLACE, place),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

class WeatherWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    private val state = WeatherState(applicationContext)
    private val prefs = state.prefs
    private val warningDownloads = mutableMapOf<String, WarningDownload>()

    override fun doWork(): Result {
        val context = applicationContext
        val morningOnly = inputData.getBoolean(WeatherWork.MORNING_ONLY, false)
        val widgetId = inputData.getInt(WeatherWork.WIDGET_ID, -1)
        val targets = if (morningOnly) emptyList() else AdvancedWidgets.targets(context)
        if (widgetId != -1) {
            val target = targets.firstOrNull { it.id == widgetId } ?: return Result.success()
            refreshWidgets(targets.filter { it.place.key == target.place.key }, emptyMap())
            return Result.success()
        }
        val place = state.place
        val settings = state.settings
        WeatherNotifications.createChannels(context)
        val rain = !morningOnly && settings.rain && rainAllowed()
        val morning = morningDate(settings) != null && WeatherNotifications.allowed(context, WeatherNotifications.MORNING)
        val umbrella = !morningOnly && umbrellaDate(settings) != null && WeatherNotifications.allowed(context, WeatherNotifications.UMBRELLA)
        val forecast = if (place != null && (rain || morning || umbrella)) downloadForecast(place) else null
        if (place != null && forecast?.forecast != null) refreshDefault(place, forecast.forecast, rain, morning, umbrella)
        val warnNotification = !morningOnly && settings.warnings && WeatherNotifications.allowed(context, WeatherNotifications.WARNINGS)
        if (place != null && warnNotification) refreshWarnings(place)
        val alreadyFetched = if (place != null && forecast != null) mapOf(place.key to forecast) else emptyMap()
        refreshWidgets(targets, alreadyFetched)
        if (morningOnly) synchronized(WeatherState.lock) {
            if (!isStopped && state.place != null && state.settings.morning) {
                WeatherWork.scheduleMorning(context, state, afterRun = true)
            }
        }
        return Result.success()
    }

    private data class ForecastDownload(val requested: Long, val forecast: NativeForecast?)
    private data class WarningDownload(val requested: Long, val warnings: List<JmaWarning>?)

    private fun downloadWarnings(place: WeatherPlace): WarningDownload? {
        val area = place.warningArea ?: return null
        val office = place.office ?: return null
        val code = place.code ?: return null
        return warningDownloads.getOrPut(area) {
            val requested = System.currentTimeMillis()
            WarningDownload(requested, runCatching { WeatherData.warnings(office, code) }.getOrNull())
        }
    }

    private fun downloadForecast(place: WeatherPlace): ForecastDownload {
        val requested = System.currentTimeMillis()
        return ForecastDownload(requested, runCatching { WeatherData.forecast(place) }.getOrNull())
    }

    private fun refreshWidgets(targets: List<WidgetTarget>, fetched: Map<String, ForecastDownload>) {
        val context = applicationContext
        val places = WidgetPlaces(context)
        for ((key, widgets) in targets.groupBy { it.place.key }) {
            if (isStopped) return
            val place = widgets.first().place
            val (requested, forecast) = fetched[key] ?: downloadForecast(place)
            synchronized(WeatherState.lock) {
                if (isStopped) return
                if (forecast != null && widgets.any { places.place(it.id)?.key == key }) {
                    AdvancedWidgets.saveForecast(state, place, requested, forecast)
                }
                for (widget in widgets) if (places.place(widget.id)?.key == key) {
                    AdvancedWidgets.render(context, widget.id, failed = forecast == null)
                }
            }
            for ((_, group) in widgets.filter { it.place.warningArea != null }.groupBy { it.place.warningArea }) {
                if (isStopped) return
                val areaPlace = group.first().place
                val download = downloadWarnings(areaPlace) ?: continue
                val warnings = download.warnings ?: continue
                synchronized(WeatherState.lock) {
                    if (isStopped) return
                    if (state.saveWidgetWarning(areaPlace, download.requested, warnings.any { it.level >= 3 })) {
                        for (widget in group) if (places.place(widget.id)?.warningArea == areaPlace.warningArea) {
                            AdvancedWidgets.render(context, widget.id, failed = forecast == null)
                        }
                    }
                }
            }
            val radar = widgets.filter { it.kind == WidgetKind.RAIN && places.place(it.id)?.key == key }
            if (radar.isNotEmpty() && !isStopped && WidgetRadar.refresh(context, place)) synchronized(WeatherState.lock) {
                for (widget in radar) if (places.place(widget.id)?.key == key) {
                    AdvancedWidgets.render(context, widget.id, failed = forecast == null)
                }
            }
        }
    }

    private fun refreshDefault(place: WeatherPlace, forecast: NativeForecast, rain: Boolean, morning: Boolean, umbrella: Boolean) {
        val now = Instant.now()
        synchronized(WeatherState.lock) {
            val current = state.place
            if (isStopped || current?.key != place.key) return
            val settings = state.settings
            if (rain && settings.rain && rainAllowed()) {
                val start = runCatching { forecast.rainStart(now) }.getOrNull()
                if (start != null && WeatherNotifications.send(applicationContext, WeatherNotifications.RAIN, 2,
                        "${current.name}の雨予報", "${start.format(weatherClock)}ごろから雨の見込み")) {
                    prefs.edit().putLong("rainSent", now.toEpochMilli()).apply()
                }
            }
            val date = if (morning) morningDate(settings) else null
            if (date != null) {
                val text = runCatching { forecast.todayText(now, remaining = false) }.getOrNull()
                if (text != null && WeatherNotifications.send(applicationContext, WeatherNotifications.MORNING, 3,
                        "${current.name}の今日の天気", text)) {
                    prefs.edit().putString("morningDate", date).apply()
                }
            }
            val evening = if (umbrella) umbrellaDate(settings) else null
            if (evening != null) {
                val text = forecast.tomorrowUmbrella(now)
                if (text != null && WeatherNotifications.send(applicationContext, WeatherNotifications.UMBRELLA, 4,
                        "${current.name}は明日、傘が必要", text)) {
                    prefs.edit().putString("umbrellaDate", evening).apply()
                }
            }
        }
    }

    private fun rainAllowed(): Boolean =
        System.currentTimeMillis() - prefs.getLong("rainSent", 0L) >= TimeUnit.HOURS.toMillis(3) &&
            WeatherNotifications.allowed(applicationContext, WeatherNotifications.RAIN)

    private fun morningDate(settings: WeatherSettings): String? {
        if (!settings.morning) return null
        val now = ZonedDateTime.now()
        val date = now.toLocalDate().toString()
        val target = now.toLocalDate().atTime(settings.morningTime).atZone(now.zone)
        return date.takeIf {
            now >= target && now < target.plusHours(MORNING_WINDOW_HOURS) && prefs.getString("morningDate", null) != date
        }
    }

    private fun umbrellaDate(settings: WeatherSettings): String? {
        if (!settings.umbrella) return null
        val now = ZonedDateTime.now()
        val date = now.toLocalDate().toString()
        return date.takeIf { now.hour in 18..20 && prefs.getString("umbrellaDate", null) != date }
    }

    private fun refreshWarnings(place: WeatherPlace) {
        val office = place.office ?: return
        val areaCode = place.code ?: return
        val key = "warnings:$office:$areaCode"
        val download = downloadWarnings(place) ?: return
        val requested = download.requested
        val warnings = download.warnings ?: return
        synchronized(WeatherState.lock) {
            val current = state.place
            if (isStopped || current?.office != office || current.code != areaCode) return
            if (!state.settings.warnings ||
                !WeatherNotifications.allowed(applicationContext, WeatherNotifications.WARNINGS) ||
                requested < prefs.getLong("$key:at", 0L)) return
            val previous = prefs.getString(key, null)?.let(::JSONObject)
            val levels = warnings.groupBy { it.family }.mapValues { (_, entries) -> entries.maxOf { it.level } }
            val snapshot = JSONObject(levels)
            // 最初の取得は比較の基準にし、次の取得から新規発表と格上げを知らせる。
            val changes = if (previous == null) emptyList() else warnings.filter {
                it.level == levels[it.family] && it.level > previous.optInt(it.family)
            }.sortedByDescending { it.level }
            if (changes.isEmpty() || WeatherNotifications.send(applicationContext, WeatherNotifications.WARNINGS, 1,
                    "${current.name}の警報・注意報", changes.joinToString("、") { it.name })) {
                prefs.edit().putString(key, snapshot.toString()).putLong("$key:at", requested).apply()
            }
        }
    }
}
