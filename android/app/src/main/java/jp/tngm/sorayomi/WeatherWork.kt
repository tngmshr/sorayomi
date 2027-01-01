package jp.tngm.sorayomi

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.os.Build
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
import java.util.concurrent.TimeUnit

internal object WeatherWork {
    private const val PERIODIC = "weather-periodic"
    private const val IMMEDIATE = "weather-immediate"
    private const val MORNING = "weather-morning"
    const val MORNING_ONLY = "morning-only"
    const val WIDGET_ID = "widget-id"
    const val MANUAL = "manual"
    private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    fun configure(context: Context, refresh: Boolean = false) {
        val state = WeatherState(context)
        val manager = WorkManager.getInstance(context)
        val settings = state.settings
        val hasPlace = state.place != null
        val needsCurrent = AdvancedWidgets.hasCurrentLocationWidget(context) && LocationPermission.hasForeground(context)
        if ((hasPlace && settings.enabled) || AdvancedWidgets.targets(context).isNotEmpty() || needsCurrent) {
            // 周期設定変更時の初回移行のみ UPDATE で作り直し、以降は KEEP で次回予定の先送りを防ぐ。
            val policy = if (state.prefs.getInt("periodicVersion", 0) < 2) {
                state.prefs.edit().putInt("periodicVersion", 2).apply()
                ExistingPeriodicWorkPolicy.UPDATE
            } else {
                ExistingPeriodicWorkPolicy.KEEP
            }
            manager.enqueueUniquePeriodicWork(PERIODIC, policy,
                PeriodicWorkRequestBuilder<WeatherWorker>(30, TimeUnit.MINUTES)
                    .setConstraints(online)
                    .setInitialDelay(30, TimeUnit.MINUTES).build())
            if (refresh) enqueueRefresh(context)
        } else {
            manager.cancelUniqueWork(PERIODIC)
            manager.cancelUniqueWork(IMMEDIATE)
        }
        if (hasPlace && settings.morning) scheduleMorning(context, state, afterRun = false)
        else manager.cancelUniqueWork(MORNING)
    }

    fun enqueueRefresh(context: Context, widgetId: Int? = null, manual: Boolean = false) {
        val builder = OneTimeWorkRequestBuilder<WeatherWorker>()
            .setInputData(workDataOf(WIDGET_ID to (widgetId ?: -1), MANUAL to manual))
        if (!manual) builder.setConstraints(online)
        val name = if (widgetId == null) IMMEDIATE else "$IMMEDIATE:$widgetId"
        val policy = if (manual || widgetId == null) ExistingWorkPolicy.REPLACE else ExistingWorkPolicy.KEEP
        WorkManager.getInstance(context).enqueueUniqueWork(name, policy, builder.build())
    }

    fun scheduleMorning(context: Context, state: WeatherState, afterRun: Boolean) {
        val now = Instant.now()
        val start = notificationWindowStart(now, state.settings.morningTime)
        val sent = state.prefs.getString("morningDate", null) == start.toLocalDate().toString()
        val target = if (sent || (afterRun && now >= start.toInstant())) start.plusDays(1) else start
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
        val rainChannel = NotificationChannel(RAIN, "1時間以内に雨・雪", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "気象庁 降水ナウキャストで60分以内に1mm/h以上の予測があるときに通知"
        }
        val umbrellaChannel = NotificationChannel(UMBRELLA, "明日の降水確率（夕方）", NotificationManager.IMPORTANCE_DEFAULT).apply {
            description = "明日の降水確率が最大70%以上のとき夕方に通知（Open-Meteo の数値予報）"
        }
        context.getSystemService(NotificationManager::class.java).createNotificationChannels(listOf(
            NotificationChannel(WARNINGS, "警報・注意報", NotificationManager.IMPORTANCE_HIGH),
            rainChannel,
            NotificationChannel(MORNING, "朝の天気", NotificationManager.IMPORTANCE_DEFAULT),
            umbrellaChannel,
        ))
    }

    fun blockedChannels(context: Context): List<String> {
        val manager = context.getSystemService(NotificationManager::class.java)
        return listOf(WARNINGS, RAIN, MORNING, UMBRELLA).filter { channel ->
            manager.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE
        }
    }

    fun allowed(context: Context, channel: String): Boolean {
        if (Build.VERSION.SDK_INT >= 33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
        val manager = context.getSystemService(NotificationManager::class.java)
        return manager.areNotificationsEnabled() && manager.getNotificationChannel(channel)?.let {
            it.importance != NotificationManager.IMPORTANCE_NONE
        } == true
    }

    fun send(context: Context, channel: String, id: Int, title: String, text: String, tag: String? = null): Boolean {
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
            context.getSystemService(NotificationManager::class.java).notify(tag, id, notification)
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
        .setAction("jp.tngm.sorayomi.OPEN_WIDGET")
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        .putExtra(WIDGET_TAB, tab).putExtra(WIDGET_PLACE, place),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

class WeatherWorker(context: Context, params: WorkerParameters) : Worker(context, params) {
    private val state = WeatherState(applicationContext)
    private val prefs = state.prefs
    private val warningDownloads = mutableMapOf<String, WarningDownload>()
    private val online by lazy {
        applicationContext.getSystemService(ConnectivityManager::class.java).activeNetwork != null
    }

    private fun retry(failed: Boolean) = failed && runAttemptCount < 2 && !isStopped

    override fun doWork(): Result {
        val context = applicationContext
        val morningOnly = inputData.getBoolean(WeatherWork.MORNING_ONLY, false)
        val widgetId = inputData.getInt(WeatherWork.WIDGET_ID, -1)
        val forceRadar = inputData.getBoolean(WeatherWork.MANUAL, false) && runAttemptCount == 0
        if (!morningOnly) {
            val shouldFetchCurrent = if (widgetId != -1) {
                WidgetPlaces(context).wantsCurrentLocation(widgetId)
            } else {
                AdvancedWidgets.hasCurrentLocationWidget(context)
            }
            if (shouldFetchCurrent) refreshCurrentLocation(context)
        }
        val targets = if (morningOnly) emptyList() else AdvancedWidgets.targets(context)
        if (widgetId != -1) {
            val target = targets.firstOrNull { it.id == widgetId } ?: return Result.success()
            val updated = refreshWidgets(targets.filter { it.place.key == target.place.key }, emptyMap(), emptyMap(), forceRadar)
            return if (retry(!updated)) Result.retry() else Result.success()
        }
        val place = state.place
        val settings = state.settings
        WeatherNotifications.createChannels(context)
        val rain = !morningOnly && place != null && settings.rain && rainAllowed(place) && isNowcastSupported(place)
        val morning = morningDate(settings) != null && WeatherNotifications.allowed(context, WeatherNotifications.MORNING)
        val umbrella = !morningOnly && umbrellaDate(settings) != null && WeatherNotifications.allowed(context, WeatherNotifications.UMBRELLA)
        // 通信はロックの外で先に済ませる
        val nowcast = if (rain) downloadNowcast(place) else null
        val forecast = if (place != null && (morning || umbrella)) downloadForecast(place) else null
        var failed = (forecast != null && forecast.forecast == null) || (rain && nowcast == null)
        if (place != null && (rain || forecast?.forecast != null)) {
            refreshDefault(place, forecast?.forecast, nowcast, rain, morning, umbrella)
        }
        val warnNotification = !morningOnly && settings.warnings && WeatherNotifications.allowed(context, WeatherNotifications.WARNINGS)
        if (place != null && warnNotification && !refreshWarnings(place)) failed = true
        val alreadyFetched = if (place != null && forecast != null) mapOf(place.key to forecast) else emptyMap()
        val alreadyFetchedNowcast = if (place != null && nowcast != null) mapOf(place.key to nowcast) else emptyMap()
        if (!refreshWidgets(targets, alreadyFetched, alreadyFetchedNowcast, forceRadar)) failed = true
        if (retry(failed) && (!morningOnly || morningDate(state.settings) != null)) return Result.retry()
        if (morningOnly) synchronized(WeatherState.lock) {
            if (!isStopped && state.place != null && state.settings.morning) {
                WeatherWork.scheduleMorning(context, state, afterRun = true)
            }
        }
        return Result.success()
    }

    private data class ForecastDownload(val requested: Long, val fetched: Long, val forecast: NativeForecast?)
    private data class WarningDownload(val requested: Long, val warnings: List<JmaWarning>?)

    private fun downloadWarnings(place: WeatherPlace): WarningDownload? {
        val area = place.warningArea ?: return null
        val office = place.office ?: return null
        val code = place.code ?: return null
        return warningDownloads.getOrPut(area) {
            val requested = System.currentTimeMillis()
            val warnings = if (online) runCatching { WeatherData.warnings(office, code) }.getOrNull() else null
            WarningDownload(requested, warnings)
        }
    }

    private fun downloadForecast(place: WeatherPlace): ForecastDownload {
        val requested = System.currentTimeMillis()
        val forecast = if (online) runCatching { WeatherData.forecast(place) }.getOrNull() else null
        return ForecastDownload(requested, System.currentTimeMillis(), forecast)
    }

    private fun downloadNowcast(place: WeatherPlace): NowcastCache? =
        if (online) runCatching { NowcastClient.fetch(place) }.getOrNull() else null

    private fun refreshCurrentLocation(context: Context) {
        if (isStopped || !LocationPermission.hasForeground(context)) return
        val acquired = NativeLocationFetcher.fetch(context)
        if (isStopped) return
        val (prev, prevResolved) = synchronized(WeatherState.lock) {
            state.currentPlace to state.currentPlaceAreaResolved
        }
        if (acquired == null) {
            if (prev != null && !prevResolved && online) {
                val resolution = NativeAreaResolver.resolve(context, state, prev.lat, prev.lon, online)
                if (resolution is AreaResolutionResult.Resolved && !isStopped) {
                    synchronized(WeatherState.lock) {
                        if (state.currentPlace?.key == prev.key) {
                            state.saveCurrentPlace(context, resolution.place, state.currentPlaceAt, areaResolved = true)
                        }
                    }
                }
            }
            return
        }
        val moved = shouldUpdateCurrentCoordinates(prev, acquired.lat, acquired.lon)
        if (!moved && prev != null && prevResolved) {
            synchronized(WeatherState.lock) {
                if (state.currentPlace?.key == prev.key) {
                    state.touchCurrentPlaceAt(acquired.timeMs)
                }
            }
            return
        }
        val targetLat = if (moved) acquired.lat else prev!!.lat
        val targetLon = if (moved) acquired.lon else prev!!.lon
        val resolution = NativeAreaResolver.resolve(context, state, targetLat, targetLon, online)
        if (isStopped) return
        synchronized(WeatherState.lock) {
            if (state.currentPlace != null && state.currentPlaceAt > acquired.timeMs) return
            if (moved) {
                when (resolution) {
                    is AreaResolutionResult.Resolved ->
                        state.saveCurrentPlace(context, resolution.place, acquired.timeMs, areaResolved = true)
                    AreaResolutionResult.Failed ->
                        state.saveCurrentPlace(
                            context,
                            WeatherPlace("現在地", targetLat, targetLon, null, null, null),
                            acquired.timeMs,
                            areaResolved = false,
                        )
                }
            } else if (prev != null && state.currentPlace?.key == prev.key) {
                when (resolution) {
                    is AreaResolutionResult.Resolved ->
                        state.saveCurrentPlace(context, resolution.place, maxOf(acquired.timeMs, state.currentPlaceAt), areaResolved = true)
                    AreaResolutionResult.Failed ->
                        state.touchCurrentPlaceAt(acquired.timeMs)
                }
            }
        }
    }

    private fun refreshWidgets(
        targets: List<WidgetTarget>,
        fetched: Map<String, ForecastDownload>,
        fetchedNowcast: Map<String, NowcastCache>,
        forceRadar: Boolean,
    ): Boolean {
        val context = applicationContext
        val places = WidgetPlaces(context)
        var success = true
        for ((key, widgets) in targets.groupBy { it.place.key }) {
            if (isStopped) return false
            val place = widgets.first().place
            val (requested, received, forecast) = fetched[key] ?: downloadForecast(place)
            if (forecast == null) success = false
            synchronized(WeatherState.lock) {
                if (isStopped) return false
                val active = widgets.filter { places.place(it.id)?.key == key }
                if (active.isNotEmpty()) {
                    AdvancedWidgets.recordForecast(state, place, requested, received, forecast)
                    for (widget in active) AdvancedWidgets.render(context, widget.id)
                }
            }
            for ((_, group) in widgets.filter { it.place.warningArea != null }.groupBy { it.place.warningArea }) {
                if (isStopped) return false
                val areaPlace = group.first().place
                val download = downloadWarnings(areaPlace) ?: continue
                val warnings = download.warnings
                if (warnings == null) success = false
                synchronized(WeatherState.lock) {
                    if (isStopped) return false
                    if (state.recordWidgetWarning(areaPlace, download.requested, warnings?.any { it.level >= 3 })) {
                        for (widget in group) if (places.place(widget.id)?.warningArea == areaPlace.warningArea) {
                            AdvancedWidgets.render(context, widget.id)
                        }
                    }
                }
            }
            val radar = widgets.filter { it.kind == WidgetKind.RAIN && places.place(it.id)?.key == key }
            if (radar.isNotEmpty() && !isStopped) {
                if (!WidgetRadar.refresh(context, place, forceRadar, online, fetchedNowcast[key])) success = false
                synchronized(WeatherState.lock) {
                    if (isStopped) return false
                    for (widget in radar) if (places.place(widget.id)?.key == key) AdvancedWidgets.render(context, widget.id)
                }
            }
        }
        synchronized(WeatherState.lock) {
            WidgetRadar.prune(
                context,
                AdvancedWidgets.targets(context).filter { it.kind == WidgetKind.RAIN }.map { it.place },
            )
        }
        return success
    }

    private fun refreshDefault(
        place: WeatherPlace,
        forecast: NativeForecast?,
        nowcast: NowcastCache?,
        rain: Boolean,
        morning: Boolean,
        umbrella: Boolean,
    ) {
        val now = Instant.now()
        synchronized(WeatherState.lock) {
            val current = state.place
            if (isStopped || current?.key != place.key) return
            val settings = state.settings
            if (rain && settings.rain && rainAllowed(current) && nowcast != null) {
                val outlook = evaluateNowcastCache(nowcast, current.key, now.toEpochMilli())
                val notice = nowcastRainNotification(current.name, outlook)
                if (notice != null && WeatherNotifications.send(applicationContext, WeatherNotifications.RAIN, 2,
                        notice.title, notice.body, tag = rainSentKey(place.key))) {
                    val sent = now.toEpochMilli()
                    prefs.edit().putLong("rainSent", sent).putLong(rainSentKey(place.key), sent).apply()
                }
            }
            if (forecast != null) {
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
                    val notice = forecast.tomorrowUmbrella(current.name, now)
                    if (notice != null && WeatherNotifications.send(applicationContext, WeatherNotifications.UMBRELLA, 4,
                            notice.title, notice.body)) {
                        prefs.edit().putString("umbrellaDate", evening).apply()
                    }
                }
            }
        }
    }

    private fun rainAllowed(place: WeatherPlace): Boolean =
        rainCooldownPassed(System.currentTimeMillis(), prefs.getLong(rainSentKey(place.key), 0L)) &&
            WeatherNotifications.allowed(applicationContext, WeatherNotifications.RAIN)

    private fun morningDate(settings: WeatherSettings): String? {
        if (!settings.morning) return null
        return notificationDate(Instant.now(), settings.morningTime)?.takeIf { prefs.getString("morningDate", null) != it }
    }

    private fun umbrellaDate(settings: WeatherSettings): String? {
        if (!settings.umbrella) return null
        return notificationDate(Instant.now())?.takeIf { prefs.getString("umbrellaDate", null) != it }
    }

    private fun refreshWarnings(place: WeatherPlace): Boolean {
        val office = place.office ?: return true
        val areaCode = place.code ?: return true
        val key = "warnings:$office:$areaCode"
        val download = downloadWarnings(place) ?: return true
        val requested = download.requested
        val warnings = download.warnings ?: return false
        synchronized(WeatherState.lock) {
            val current = state.place
            if (isStopped || current?.office != office || current.code != areaCode) return true
            if (!state.settings.warnings ||
                !WeatherNotifications.allowed(applicationContext, WeatherNotifications.WARNINGS) ||
                requested < prefs.getLong("$key:at", 0L)) return true
            val previous = prefs.getString(key, null)?.let { runCatching { JSONObject(it) }.getOrNull() }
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
        return true
    }
}
