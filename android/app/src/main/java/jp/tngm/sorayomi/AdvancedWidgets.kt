package jp.tngm.sorayomi

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.TransactionTooLargeException
import android.util.SizeF
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import androidx.core.os.BundleCompat
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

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
            val places = WidgetPlaces(context)
            if (AdvancedWidgets.kindOf(context, id)?.receiver == javaClass &&
                (places.place(id) != null || (places.wantsCurrentLocation(id) && LocationPermission.hasForeground(context)))
            ) {
                WeatherWork.enqueueRefresh(context, id, manual = true)
            }
            return
        }
        super.onReceive(context, intent)
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        synchronized(WeatherState.lock) {
            val stale = AdvancedWidgets.hasStaleForecast(context, System.currentTimeMillis(), Duration.ofMinutes(25).toMillis(), ids)
            if (stale) {
                for (id in ids) AdvancedWidgets.render(context, id)
                WeatherWork.configure(context, refresh = true)
            } else {
                AdvancedWidgets.renderAll(context)
                WeatherWork.configure(context, refresh = false)
            }
        }
    }

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) {
        synchronized(WeatherState.lock) { AdvancedWidgets.render(context, id, resizedOptions = options) }
    }

    override fun onDeleted(context: Context, ids: IntArray) {
        synchronized(WeatherState.lock) {
            WidgetPlaces(context).remove(ids)
            WidgetRadar.prune(
                context,
                AdvancedWidgets.targets(context).filter { it.kind == WidgetKind.RAIN }.map { it.place },
            )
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

internal data class WidgetTarget(
    val id: Int,
    val kind: WidgetKind,
    val place: WeatherPlace,
    val isCurrentLocation: Boolean = false,
)

internal object AdvancedWidgets {
    const val REFRESH = "jp.tngm.sorayomi.WIDGET_REFRESH"
    private val updatedFormat = DateTimeFormatter.ofPattern("H:mm", Locale.JAPAN)
    private val clockFormat = DateTimeFormatter.ofPattern("HH:mm", Locale.JAPAN).withZone(japanZone)
    private val datedFormat = DateTimeFormatter.ofPattern("M/d H:mm", Locale.JAPAN)
    private val radarDefault = SizeF(280f, 126f)

    fun kindOf(context: Context, id: Int): WidgetKind? {
        val provider = AppWidgetManager.getInstance(context).getAppWidgetInfo(id)?.provider ?: return null
        return WidgetKind.entries.firstOrNull { ComponentName(context, it.receiver) == provider }
    }

    private fun ids(context: Context, kind: WidgetKind): IntArray = AppWidgetManager.getInstance(context)
        .getAppWidgetIds(ComponentName(context, kind.receiver))

    fun hasWidgets(context: Context): Boolean = WidgetKind.entries.any { ids(context, it).isNotEmpty() }

    fun hasCurrentLocationWidget(context: Context): Boolean {
        val places = WidgetPlaces(context)
        return WidgetKind.entries.any { kind ->
            ids(context, kind).any { id -> places.wantsCurrentLocation(id) }
        }
    }

    fun targets(context: Context): List<WidgetTarget> {
        val places = WidgetPlaces(context)
        return WidgetKind.entries.flatMap { kind ->
            ids(context, kind).asIterable().mapNotNull { id ->
                places.resolve(id)?.let { WidgetTarget(id, kind, it.place, it.isCurrentLocation) }
            }
        }
    }

    fun renderAll(context: Context) {
        for (kind in WidgetKind.entries) for (id in ids(context, kind)) render(context, id)
    }

    fun hasStaleForecast(context: Context, nowMs: Long, maxAgeMs: Long, widgetIds: IntArray? = null): Boolean {
        val places = WidgetPlaces(context)
        val state = WeatherState(context)
        val targetList = if (widgetIds != null) {
            widgetIds.asIterable().mapNotNull { id ->
                val kind = kindOf(context, id) ?: return@mapNotNull null
                places.place(id)?.let { Triple(id, kind, it) }
            }
        } else {
            targets(context).map { Triple(it.id, it.kind, it.place) }
        }
        for ((_, kind, place) in targetList) {
            val weatherKey = "advancedForecast:${place.key}"
            val canReadOldForecast = kind == WidgetKind.BASIC && place.key == state.place?.key
            val payload = state.prefs.getString(weatherKey, null)
            val cached = payload ?: if (canReadOldForecast) state.prefs.getString("widgetForecast", null) else null
            val updated = when {
                payload != null -> state.prefs.getLong("$weatherKey:fetchedAt", state.prefs.getLong("$weatherKey:at", 0))
                cached != null -> state.prefs.getLong("widgetAt", 0)
                else -> 0L
            }
            val failed = state.prefs.getBoolean("$weatherKey:failed", false)
            if (failed || isForecastOlderThan(nowMs, updated, maxAgeMs)) return true
        }
        return false
    }

    private fun parseCache(payload: String?) = payload?.let { runCatching { NativeForecast(JSONObject(it)) }.getOrNull() }

    fun recordForecast(state: WeatherState, place: WeatherPlace, requested: Long, fetched: Long, forecast: NativeForecast?) {
        val key = "advancedForecast:${place.key}"
        val previousAttempt = maxOf(state.prefs.getLong("$key:at", 0), state.prefs.getLong("$key:attemptAt", 0))
        if (requested < previousAttempt) return
        val edit = state.prefs.edit().putLong("$key:attemptAt", requested).putBoolean("$key:failed", forecast == null)
        if (forecast != null) {
            val previous = parseCache(state.prefs.getString(key, null))
            val data = if (previous == null) forecast else forecast.fillMissingFrom(previous)
            edit.putString(key, data.data.toString()).putLong("$key:at", requested).putLong("$key:fetchedAt", fetched)
        }
        edit.apply()
    }

    fun render(context: Context, id: Int, resizedOptions: Bundle? = null) {
        val kind = kindOf(context, id) ?: return
        val places = WidgetPlaces(context)
        val resolved = places.resolve(id)
        val place = resolved?.place
        val isCurrentLocation = resolved?.isCurrentLocation == true
        val state = WeatherState(context)
        val weatherKey = place?.let { "advancedForecast:${it.key}" }
        val canReadOldForecast = kind == WidgetKind.BASIC && place != null && place.key == state.place?.key
        val payload = weatherKey?.let { state.prefs.getString(it, null) }
        val cached = payload ?: if (canReadOldForecast) state.prefs.getString("widgetForecast", null) else null
        val forecast = parseCache(cached)
        val updated = when {
            payload != null -> state.prefs.getLong("$weatherKey:fetchedAt", state.prefs.getLong("$weatherKey:at", 0))
            cached != null -> state.prefs.getLong("widgetAt", 0)
            else -> 0L
        }
        val now = Instant.now()
        val nowMs = now.toEpochMilli()
        val failed = weatherKey != null && state.prefs.getBoolean("$weatherKey:failed", false)
        val warningFailed = place != null && state.widgetWarningFailed(place)
        val stale = isWidgetStale(nowMs, updated)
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
        val updatedText = if (forecast != null && updated > 0) {
            val time = forecast.localTime(Instant.ofEpochMilli(updated))
            val showDate = !kind.isSmall && time.toLocalDate() != forecast.localTime(now).toLocalDate()
            time.format(if (showDate) datedFormat else updatedFormat)
        } else ""
        val status = when {
            place == null && places.wantsCurrentLocation(id) && LocationPermission.hasForeground(context) -> "現在地の取得を待っています"
            place == null -> "アプリで地点を登録してください"
            failed && forecast == null -> "天気を取得できませんでした"
            forecast == null -> "天気の更新を待っています"
            else -> null
        }
        val manager = AppWidgetManager.getInstance(context)
        val options = resizedOptions ?: manager.getAppWidgetOptions(id)
        val radar = place?.takeIf { kind == WidgetKind.RAIN }?.let { WidgetRadar.cached(context, it) }
        val rawSelection = places.selection(id).orEmpty()
        val openPlaceId = if (isCurrentLocation) {
            WIDGET_PLACE_CURRENT
        } else if (rawSelection == WIDGET_PLACE_CURRENT || rawSelection == WIDGET_PLACE_DEFAULT) {
            ""
        } else {
            rawSelection
        }
        val placeLabel = place?.let { formatWidgetPlaceName(it.name, isCurrentLocation, compact = kind.isSmall) }
        val placeSpeechName = place?.let { formatWidgetPlaceName(it.name, isCurrentLocation, compact = false) }
        val open = widgetAppIntent(context, id, kind.tab, openPlaceId)
        val config = Intent(context, WidgetPlaceActivity::class.java).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
        val configure = PendingIntent.getActivity(context, id, config, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val refresh = Intent(context, kind.receiver).setAction(REFRESH).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
        val refreshIntent = PendingIntent.getBroadcast(context, id, refresh, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val text = themed.getColor(R.color.widget_text)
        val muted = themed.getColor(R.color.widget_muted)
        // 雨雲ウィジェットは clipToOutline と stroke の組み合わせで背景が枠線色になるため枠線なしを使う
        val rain = kind == WidgetKind.RAIN
        val background = when (appearance.opacity) {
            WidgetOpacity.CLEAR -> R.drawable.widget_background_clear
            WidgetOpacity.HALF -> when {
                rain && night -> R.drawable.widget_rain_background_dark_half
                rain -> R.drawable.widget_rain_background_light_half
                night -> R.drawable.widget_background_dark_half
                else -> R.drawable.widget_background_light_half
            }
            WidgetOpacity.SOLID -> when {
                rain && night -> R.drawable.widget_rain_background_dark_solid
                rain -> R.drawable.widget_rain_background_light_solid
                night -> R.drawable.widget_background_dark_solid
                else -> R.drawable.widget_background_light_solid
            }
        }

        val chartDefault = when (kind) {
            WidgetKind.FOUR_DAY -> SizeF(260f, 126f)
            WidgetKind.TEMPERATURE -> SizeF(290f, 154f)
            WidgetKind.RAIN_TIMELINE -> SizeF(280f, 96f)
            WidgetKind.RAIN -> radarDefault
            else -> null
        }

        try {
            fun layout(
                expanded: Boolean,
                chartSize: SizeF? = null,
                quality: Float = 1f,
                maxPixels: Int = WidgetGraphics.DEFAULT_MAX_PIXELS,
                bitmapCache: MutableMap<String, Bitmap> = mutableMapOf(),
            ): RemoteViews {
                val resource = if (kind.isSmall) {
                    if (expanded) R.layout.widget_small_wide else R.layout.widget_small
                } else kind.layout
                val views = RemoteViews(context.packageName, resource)
                views.setInt(R.id.advanced_root, "setBackgroundResource", background)
                views.setOnClickPendingIntent(R.id.advanced_root, open)
                val statusColor = if (night) 0xFFFFDCB3.toInt() else 0xFF75430A.toInt()
                views.setViewVisibility(R.id.advanced_warning, if (warning) View.VISIBLE else View.GONE)
                views.setInt(R.id.advanced_warning, "setBackgroundColor", if (night) 0xFF55413C.toInt() else 0xFFFFE1B9.toInt())
                views.setTextColor(R.id.advanced_warning, statusColor)
                val radarFailed = radar?.failed == true
                val radarStale = radar != null && isWidgetStale(nowMs, radar.at)
                val issue = failed || stale || warningFailed || radarFailed || radarStale
                val updateDescription = buildList {
                    add(if (updatedText.isEmpty()) "天気の取得時刻なし" else "天気の取得 $updatedText")
                    if (failed) add("天気の更新に失敗")
                    if (stale) add("天気は古いデータ")
                    if (warningFailed) add("警報・注意報の更新に失敗")
                    if (radar != null) {
                        if (radar.at > 0) add("雨雲画像の取得 ${datedFormat.withZone(japanZone).format(Instant.ofEpochMilli(radar.at))}")
                        if (radar.failed) add("雨雲画像の更新に失敗")
                        if (radarStale) add("雨雲画像は古いデータ")
                    }
                    add("ウィジェットの設定を開く")
                }.joinToString("。")
                val marker = when {
                    failed || warningFailed || radarFailed -> if (kind.isSmall && !expanded) "!" else "失敗 "
                    stale || radarStale -> if (kind.isSmall) "旧" else "旧 "
                    else -> ""
                }
                val acquisition = updatedText.ifEmpty {
                    if (radar != null && radar.at > 0) "雨雲 ${updatedFormat.withZone(japanZone).format(Instant.ofEpochMilli(radar.at))}"
                    else "—"
                }
                views.setTextViewText(R.id.advanced_updated, marker + acquisition)
                views.setTextColor(R.id.advanced_updated, if (issue) statusColor else muted)
                views.setContentDescription(R.id.advanced_updated, updateDescription)
                views.setOnClickPendingIntent(R.id.advanced_updated, configure)
                if (!kind.isSmall || expanded) {
                    views.setTextViewText(R.id.advanced_place, placeLabel ?: context.getString(R.string.widget_choose_place))
                    views.setContentDescription(R.id.advanced_place, placeSpeechName ?: context.getString(R.string.widget_choose_place))
                    views.setTextColor(R.id.advanced_place, text)
                }
                views.setViewVisibility(R.id.advanced_refresh, if (place == null) View.GONE else View.VISIBLE)
                views.setInt(R.id.advanced_refresh, "setColorFilter", muted)
                views.setOnClickPendingIntent(R.id.advanced_refresh, refreshIntent)

                when (kind) {
                    WidgetKind.BASIC -> renderBasic(views, forecast, mood.takeIf { state.showCat }, now, status, expanded, text, muted)
                    WidgetKind.FOUR_DAY -> {
                        renderCat(views, mood.takeIf { state.showCat })
                        renderDays(themed, checkNotNull(chartSize), views, forecast?.widgetDays(now), status, quality, maxPixels, bitmapCache)
                    }
                    WidgetKind.TEMPERATURE -> {
                        views.setTextColor(R.id.advanced_current, text)
                        views.setTextColor(R.id.advanced_status, muted)
                        renderTemperature(themed, checkNotNull(chartSize), views, forecast, status, now, quality, maxPixels, bitmapCache)
                    }
                    WidgetKind.RAIN -> {
                        views.setTextColor(R.id.widget_weather_line, text)
                        val radarStatus = when {
                            radar?.failed == true -> "雨雲の更新に失敗"
                            radar != null && isWidgetStale(nowMs, radar.at) -> "雨雲画像が古くなっています"
                            else -> null
                        }
                        renderRain(themed, checkNotNull(chartSize), views, place, radar, forecast, mood,
                            state.showCat, radarStatus ?: status, open, now, quality, maxPixels, bitmapCache)
                    }
                    WidgetKind.SMALL, WidgetKind.WIDE -> renderSmall(views, forecast, mood.takeIf { appearance.cat },
                        now, placeSpeechName, status, expanded, text, muted)
                    WidgetKind.RAIN_TIMELINE -> {
                        views.setTextColor(R.id.advanced_status, text)
                        renderRainTimeline(themed, checkNotNull(chartSize), views, placeLabel,
                            forecast?.rainTimeline(now), status, quality, maxPixels, bitmapCache)
                    }
                }
                return views
            }

            val minWidth = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, if (kind == WidgetKind.SMALL) 54 else 115)
            val minHeight = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 62)
            val expandedSize = when {
                kind.isSmall -> SizeF(112f, 48f)
                kind == WidgetKind.BASIC -> SizeF(130f, 82f)
                else -> null
            }
            if (chartDefault != null) {
                val sizes = widgetSizes(options, chartDefault)
                val uniqueCount = sizes.map { it.width.roundToInt() to it.height.roundToInt() }.distinct().size
                val perImageMaxPixels = widgetPerImageMaxPixels(uniqueCount)
                for (quality in floatArrayOf(1.0f, 0.6f, 0.35f)) {
                    val bitmapCache = mutableMapOf<String, Bitmap>()
                    val views = sizedViews(options, chartDefault, sizes) {
                        layout(false, it, quality, perImageMaxPixels, bitmapCache)
                    }
                    try {
                        manager.updateAppWidget(id, views)
                        return
                    } catch (error: Exception) {
                        if (error !is RuntimeException && error !is TransactionTooLargeException) throw error
                    } finally {
                        recycleBitmaps(bitmapCache.values, exclude = radar?.current)
                    }
                }
                val fallbackCache = mutableMapOf<String, Bitmap>()
                try {
                    manager.updateAppWidget(id, layout(false, sizes.first(), 0.35f, 48_000, fallbackCache))
                } finally {
                    recycleBitmaps(fallbackCache.values, exclude = radar?.current)
                }
                return
            }
            val views = when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && expandedSize != null ->
                    RemoteViews(mapOf(SizeF(1f, 1f) to layout(false), expandedSize to layout(true)))
                else -> layout(expandedSize != null && minWidth >= expandedSize.width && minHeight >= expandedSize.height)
            }
            manager.updateAppWidget(id, views)
        } finally {
            radar?.current?.let { if (!it.isRecycled) it.recycle() }
        }
    }

    private fun recycleBitmaps(bitmaps: Collection<Bitmap>, exclude: Bitmap? = null) {
        val unique = HashSet<Bitmap>(bitmaps.size)
        for (bmp in bitmaps) {
            if (bmp === exclude) continue
            if (unique.add(bmp) && !bmp.isRecycled) bmp.recycle()
        }
    }

    private fun widgetSizes(options: Bundle, default: SizeF): List<SizeF> {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val sizes = BundleCompat.getParcelableArrayList(options, AppWidgetManager.OPTION_APPWIDGET_SIZES, SizeF::class.java)
                .orEmpty().filter { it.width > 0 && it.height > 0 }.distinct()
            if (sizes.isNotEmpty()) return sizes.take(4)
        }

        val minWidth = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH).takeIf { it > 0 } ?: default.width.toInt()
        val minHeight = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT).takeIf { it > 0 } ?: default.height.toInt()
        val maxWidth = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH).coerceAtLeast(minWidth)
        val maxHeight = options.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT).coerceAtLeast(minHeight)
        val portrait = SizeF(minWidth.toFloat(), maxHeight.toFloat())
        val landscape = SizeF(maxWidth.toFloat(), minHeight.toFloat())
        return listOf(portrait, landscape).distinct()
    }

    private fun sizedViews(
        options: Bundle,
        default: SizeF,
        sizes: List<SizeF> = widgetSizes(options, default),
        create: (SizeF) -> RemoteViews,
    ): RemoteViews {
        if (sizes.size == 1) return create(sizes.single())
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            BundleCompat.getParcelableArrayList(options, AppWidgetManager.OPTION_APPWIDGET_SIZES, SizeF::class.java)
                .orEmpty().any { it.width > 0 && it.height > 0 }) return RemoteViews(sizes.associateWith(create))
        return RemoteViews(create(sizes[1]), create(sizes[0]))
    }

    private fun renderBasic(
        views: RemoteViews,
        forecast: NativeForecast?,
        cat: WeatherCat?,
        now: Instant,
        status: String?,
        expanded: Boolean,
        text: Int,
        muted: Int,
    ) {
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

    private fun renderSmall(
        views: RemoteViews,
        forecast: NativeForecast?,
        cat: WeatherCat?,
        now: Instant,
        placeName: String?,
        status: String?,
        expanded: Boolean,
        text: Int,
        muted: Int,
    ) {
        val current = forecast?.smallWeather(now)
        val temperature = current?.temperature ?: "—"
        val probability = current?.probability ?: "—"
        views.setImageViewResource(R.id.widget_small_icon, widgetIcon(current?.code ?: -1, current?.daylight ?: true).image)
        views.setContentDescription(R.id.widget_small_icon, status ?: weatherName(current?.code ?: -1, current?.daylight == false))
        views.setTextViewText(R.id.widget_small_temp, temperature)
        views.setContentDescription(R.id.widget_small_temp, listOfNotNull(placeName, "気温 $temperature").joinToString("、"))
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

    private fun renderDays(
        context: Context,
        size: SizeF,
        views: RemoteViews,
        days: List<WidgetDay>?,
        status: String?,
        quality: Float,
        maxPixels: Int,
        bitmapCache: MutableMap<String, Bitmap>,
    ) {
        views.setTextColor(R.id.advanced_status, context.getColor(R.color.widget_muted))
        views.setViewVisibility(R.id.advanced_status, if (status == null) View.GONE else View.VISIBLE)
        views.setTextViewText(R.id.advanced_status, status)
        views.setViewVisibility(R.id.widget_days, if (days == null) View.GONE else View.VISIBLE)
        views.removeAllViews(R.id.widget_days)
        val compact = size.height < 96f
        val narrow = size.width < 250f || compact
        val iconDp = fourDayIconDp(size.width, size.height, compact)
        val columnLayout = if (compact) R.layout.widget_day_column_compact else R.layout.widget_day_column
        val iconMaxPixels = maxOf(16_000, maxPixels / 4)
        val textColor = context.getColor(R.color.widget_text)
        val highColor = context.getColor(R.color.widget_high)
        val lowColor = context.getColor(R.color.widget_low)
        val mutedColor = context.getColor(R.color.widget_muted)

        for (day in days.orEmpty()) {
            val column = RemoteViews(context.packageName, columnLayout)
            val dateColor = when (day.date.dayOfWeek) {
                DayOfWeek.SATURDAY -> lowColor
                DayOfWeek.SUNDAY -> highColor
                else -> textColor
            }
            column.setTextColor(R.id.widget_day_date, dateColor)
            column.setTextViewText(R.id.widget_day_date, formatDayDate(day.date))

            val plan = dayIconPlan(day.summary, day.code)
            val cacheKey = "day:${iconDp}:${plan.main}:${plan.join}:${plan.sub}:${plan.extraStorm}"
            val iconBmp = bitmapCache.getOrPut(cacheKey) {
                WidgetGraphics.dayWeatherIcon(context, iconDp, plan, quality, iconMaxPixels)
            }
            column.setImageViewBitmap(R.id.widget_day_icon, iconBmp)

            column.setTextColor(R.id.widget_day_high, highColor)
            column.setTextColor(R.id.widget_day_low, lowColor)
            column.setTextViewText(R.id.widget_day_high, formatDayTemp(day.high, narrow))
            column.setTextViewText(R.id.widget_day_low, formatDayTemp(day.low, narrow))

            val rain = if (day.rain.isFinite()) "${day.rain.roundToInt()}%" else "―"
            column.setTextColor(R.id.widget_day_probability, mutedColor)
            column.setTextViewText(R.id.widget_day_probability, rain)

            column.setContentDescription(
                R.id.widget_day_column,
                formatDayAccessibility(day.date, day.summary, day.code, day.high, day.low, day.rain),
            )
            views.addView(R.id.widget_days, column)
        }
    }

    private fun renderTemperature(
        context: Context,
        size: SizeF,
        views: RemoteViews,
        forecast: NativeForecast?,
        status: String?,
        now: Instant,
        quality: Float,
        maxPixels: Int,
        bitmapCache: MutableMap<String, Bitmap>,
    ) {
        val series = forecast?.let { it.widgetTemperatures(it.localTime(now)) }
        val hasData = series?.highest != null || series?.past?.any { it?.temperature != null } == true
        views.setTextViewText(R.id.advanced_current, forecast?.widgetCurrent(now) ?: "気温グラフ")
        views.setViewVisibility(R.id.advanced_status, if (hasData) View.GONE else View.VISIBLE)
        views.setTextViewText(R.id.advanced_status, status ?: "気温のデータがありません")
        views.setViewVisibility(R.id.widget_graph, if (hasData) View.VISIBLE else View.GONE)
        if (hasData) {
            val cacheKey = "temp:${size.width.roundToInt()}x${size.height.roundToInt()}"
            val bmp = bitmapCache.getOrPut(cacheKey) {
                WidgetGraphics.temperature(context, size, series, quality, maxPixels)
            }
            views.setImageViewBitmap(R.id.widget_graph, bmp)
            val range = listOfNotNull(series.highest?.let { "最高 ${it.value}℃" }, series.lowest?.let { "最低 ${it.value}℃" })
            views.setContentDescription(R.id.widget_graph, (listOf("気温、実線は今後24時間、点線は過去24時間") + range).joinToString("、"))
        }
    }

    private fun renderRain(
        context: Context,
        size: SizeF,
        views: RemoteViews,
        place: WeatherPlace?,
        radar: WidgetRadar.Cached?,
        forecast: NativeForecast?,
        mood: WeatherCat?,
        showCat: Boolean,
        status: String?,
        open: PendingIntent,
        now: Instant,
        quality: Float,
        maxPixels: Int,
        bitmapCache: MutableMap<String, Bitmap>,
    ) {
        val showGraph = showRadarGraph(size.width, size.height)
        val rawMap = radar?.current
        val hasMap = rawMap != null
        views.setViewVisibility(R.id.widget_map_column, if (hasMap) View.VISIBLE else View.GONE)

        val nowcastOutlook = if (place != null && isNowcastSupported(place)) {
            evaluateNowcastCache(radar?.nowcast, place.key, now.toEpochMilli())
        } else {
            NowcastOutlook(NowcastKind.OUTSIDE)
        }
        val summary = status ?: formatNowcastWidgetSummary(nowcastOutlook, forecast?.threeHourMaxPop(now))
        val description = if (status == null && nowcastOutlook.basetimeMs != null &&
            nowcastOutlook.kind in setOf(NowcastKind.START, NowcastKind.STOP, NowcastKind.NONE, NowcastKind.CONTINUES)
        ) {
            "$summary（気象庁 降水ナウキャスト ${formatNowcastTime(nowcastOutlook.basetimeMs)}発表）"
        } else {
            summary
        }
        views.setTextViewText(R.id.widget_weather_line, summary)
        views.setContentDescription(R.id.widget_weather_line, description)
        views.setTextViewTextSize(R.id.widget_weather_line, TypedValue.COMPLEX_UNIT_SP, if (showGraph) 14f else 13f)
        renderCat(views, if (showCat) mood else null)

        if (rawMap != null) {
            val mapMaxPixels = if (showGraph) (maxPixels * 2) / 3 else maxPixels
            val cap = maxOf(16_000f, mapMaxPixels * quality * quality)
            val pixels = rawMap.width.toFloat() * rawMap.height.toFloat()
            val mapBmp = if (pixels > cap) {
                val scale = sqrt(cap / pixels)
                val targetW = max(1, (rawMap.width * scale).roundToInt())
                val targetH = max(1, (rawMap.height * scale).roundToInt())
                val cacheKey = "map:${targetW}x${targetH}"
                bitmapCache.getOrPut(cacheKey) { Bitmap.createScaledBitmap(rawMap, targetW, targetH, true) }
            } else {
                rawMap
            }
            views.setImageViewBitmap(R.id.widget_map, mapBmp)
            views.setOnClickPendingIntent(R.id.widget_map, open)
            views.setOnClickPendingIntent(R.id.widget_gsi_credit, WidgetRadar.creditIntent(context))
            val observedAt = radar.observedAt
            if (observedAt > 0L) {
                views.setViewVisibility(R.id.widget_map_time, View.VISIBLE)
                views.setTextViewText(R.id.widget_map_time, clockFormat.format(Instant.ofEpochMilli(observedAt)))
            } else {
                views.setViewVisibility(R.id.widget_map_time, View.GONE)
            }
        } else {
            views.setViewVisibility(R.id.widget_map_time, View.GONE)
        }

        val showChart = showGraph && forecast != null
        views.setViewVisibility(R.id.widget_rain_band, if (showChart) View.VISIBLE else View.GONE)
        if (showChart) {
            val chart = forecast.radarBarChart(now)
            val graphWidth = (size.width * 0.52f - 14f).roundToInt().coerceAtLeast(96)
            val graphHeight = (size.height - 62f).roundToInt().coerceAtLeast(36)
            val chartMaxPixels = maxOf(16_000, maxPixels / 3)
            val cacheKey = "radarChart:${graphWidth}x${graphHeight}"
            val bmp = bitmapCache.getOrPut(cacheKey) {
                WidgetGraphics.radarChart(context, graphWidth, graphHeight, chart, quality, chartMaxPixels)
            }
            views.setImageViewBitmap(R.id.widget_rain_band, bmp)
            views.setContentDescription(
                R.id.widget_rain_band,
                when {
                    chart.bars.all { it.rainRate == null && it.snowRate == null } -> "降水データなし"
                    chart.bars.any { (it.snowRate ?: 0.0) >= 0.05 } -> "1時間前から3時間後までの雨と雪の棒グラフ"
                    chart.bars.any { (it.rainRate ?: 0.0) >= 0.05 } -> "1時間前から3時間後までの雨量の棒グラフ"
                    else -> "1時間前から3時間後まで降水量は0"
                },
            )
        }
    }

    private fun renderRainTimeline(
        context: Context,
        size: SizeF,
        views: RemoteViews,
        placeName: String?,
        timeline: RainTimeline?,
        status: String?,
        quality: Float,
        maxPixels: Int,
        bitmapCache: MutableMap<String, Bitmap>,
    ) {
        val message = status ?: timeline?.timelineSummary() ?: "降水データなし"
        val metrics = context.resources.displayMetrics
        val lineHeight = ceil(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 12f, metrics) / metrics.density * 1.25f)
        val headerHeight = maxOf(20f, lineHeight) + 4f
        val summaryOnOwnLine = size.height - headerHeight - lineHeight >= 26f
        views.setViewVisibility(R.id.advanced_status, if (summaryOnOwnLine) View.VISIBLE else View.GONE)
        if (summaryOnOwnLine) views.setTextViewText(R.id.advanced_status, message)
        else views.setTextViewText(R.id.advanced_place, listOfNotNull(message, placeName).joinToString("　"))
        val hasRoom = size.height - headerHeight >= 19f
        views.setViewVisibility(R.id.widget_rain_timeline, if (timeline == null || !hasRoom) View.GONE else View.VISIBLE)
        if (timeline != null && hasRoom) {
            val graphWidth = (size.width - 14).roundToInt()
            val graphHeight = (size.height - headerHeight - if (summaryOnOwnLine) lineHeight else 0f).roundToInt()
            val cacheKey = "timeline:$graphWidth:$graphHeight"
            val bmp = bitmapCache.getOrPut(cacheKey) {
                WidgetGraphics.rainTimeline(context, graphWidth, graphHeight, timeline, quality, maxPixels)
            }
            views.setImageViewBitmap(R.id.widget_rain_timeline, bmp)
            views.setContentDescription(R.id.widget_rain_timeline, "この先14時間の時間別雨量・雪量。棒が高いほど強く、斜線は欠測")
        }
    }
}
