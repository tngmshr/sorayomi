package jp.tngm.sorayomi

import android.content.Context
import org.json.JSONObject
import java.time.LocalTime
import java.util.concurrent.TimeUnit

internal data class WeatherPlace(
    val name: String,
    val lat: Double,
    val lon: Double,
    val office: String?,
    val class10: String?,
    val code: String?,
) {
    val key: String get() = "$lat,$lon"
    val warningArea: String? get() = if (office != null && code != null) "$office:$code" else null

    fun toJson() = JSONObject().put("name", name).put("lat", lat).put("lon", lon)
        .put("office", office).put("class10", class10).put("code", code)

    companion object {
        fun fromJson(json: JSONObject): WeatherPlace {
            val name = json.optString("name").trim()
            val lat = json.optDouble("lat")
            val lon = json.optDouble("lon")
            require(name.isNotEmpty() && name.length <= 200 && lat in -90.0..90.0 && lon in -180.0..180.0)
            fun code(key: String, length: Int) = json.optString(key).takeIf {
                it.length == length && it.all { digit -> digit in '0'..'9' }
            }
            return WeatherPlace(name, roundCoord4(lat), roundCoord4(lon), code("office", 6), code("class10", 6), code("code", 7))
        }
    }
}

internal data class WeatherSettings(
    val warnings: Boolean,
    val rain: Boolean,
    val morning: Boolean,
    val morningTime: LocalTime,
    val umbrella: Boolean = false,
) {
    val enabled: Boolean get() = warnings || rain || morning || umbrella

    fun toJson() = JSONObject().put("warnings", warnings).put("rain", rain).put("morning", morning)
        .put("morningTime", morningTime.toString()).put("umbrella", umbrella)

    companion object {
        fun fromJson(json: JSONObject) = WeatherSettings(
            json.getBoolean("warnings"), json.getBoolean("rain"), json.getBoolean("morning"),
            LocalTime.parse(json.getString("morningTime").also { require(it.matches(Regex("[0-9]{2}:[0-9]{2}"))) }),
            json.optBoolean("umbrella", false),
        )
    }
}

internal class WeatherState(context: Context) {
    val prefs = context.getSharedPreferences("weather", Context.MODE_PRIVATE)
    val settings: WeatherSettings
        get() = prefs.getString("settings", null)?.let { WeatherSettings.fromJson(JSONObject(it)) }
            ?: WeatherSettings(false, false, false, LocalTime.of(7, 0))
    val place: WeatherPlace?
        get() = prefs.getString("place", null)?.let { WeatherPlace.fromJson(JSONObject(it)) }
    var widgetLocationMode: WidgetLocationMode
        get() = WidgetLocationMode.fromWire(prefs.getString("widgetLocationMode", null))
        set(value) { prefs.edit().putString("widgetLocationMode", value.wire).apply() }
    val currentPlace: WeatherPlace?
        get() = prefs.getString("currentPlace", null)?.let { runCatching { WeatherPlace.fromJson(JSONObject(it)) }.getOrNull() }
    val currentPlaceAt: Long
        get() = prefs.getLong("currentPlaceAt", 0L)
    val currentPlaceAreaResolved: Boolean
        get() = prefs.getBoolean("currentPlaceAreaResolved", false)
    var showCat: Boolean
        get() = prefs.getBoolean("showCat", true)
        set(value) { prefs.edit().putBoolean("showCat", value).apply() }

    fun widgetHasWarning(place: WeatherPlace, now: Long = System.currentTimeMillis()): Boolean {
        val area = place.warningArea ?: return false
        val key = "widgetWarning:$area"
        val at = prefs.getLong("$key:at", 0L)
        val (updated, warning) = if (at > 0L) at to prefs.getBoolean(key, false)
        else if (area == prefs.getString("widgetWarningArea", null))
            prefs.getLong("widgetWarningAt", 0L) to prefs.getBoolean("widgetHasWarning", false)
        else return false
        return warning && now - updated in 0..TimeUnit.HOURS.toMillis(1)
    }

    fun widgetWarningFailed(place: WeatherPlace): Boolean =
        place.warningArea?.let { prefs.getBoolean("widgetWarning:$it:failed", false) } == true

    fun recordWidgetWarning(place: WeatherPlace, requested: Long, warning: Boolean?): Boolean {
        val area = place.warningArea ?: return false
        val key = "widgetWarning:$area"
        if (requested < maxOf(prefs.getLong("$key:at", 0L), prefs.getLong("$key:attemptAt", 0L))) return false
        val previous = widgetHasWarning(place)
        val failed = widgetWarningFailed(place)
        val edit = prefs.edit().putLong("$key:attemptAt", requested).putBoolean("$key:failed", warning == null)
        if (warning != null) edit.putLong("$key:at", requested).putBoolean(key, warning)
        edit.apply()
        return failed != (warning == null) || previous != widgetHasWarning(place)
    }

    fun savePlace(place: WeatherPlace?) {
        val edit = prefs.edit().putString("place", place?.toJson()?.toString())
        if (place?.key != this.place?.key) edit.remove("widgetForecast").remove("widgetAt")
        edit.apply()
    }

    fun saveCurrentPlace(context: Context, place: WeatherPlace?, acquiredAt: Long, areaResolved: Boolean) {
        val old = currentPlace
        val edit = prefs.edit()
            .putString("currentPlace", place?.toJson()?.toString())
            .putLong("currentPlaceAt", acquiredAt)
            .putBoolean("currentPlaceAreaResolved", areaResolved)
        if (old != null && old.key != place?.key) {
            val registered = runCatching { WidgetPlaces(context).registered.values }.getOrDefault(emptyList())
            if (!isPlaceKeyReferenced(old.key, this.place, place, registered)) {
                val cacheKey = "advancedForecast:${old.key}"
                edit.remove(cacheKey)
                    .remove("$cacheKey:at")
                    .remove("$cacheKey:attemptAt")
                    .remove("$cacheKey:fetchedAt")
                    .remove("$cacheKey:failed")
            }
        }
        edit.apply()
    }

    fun touchCurrentPlaceAt(acquiredAt: Long) {
        if (acquiredAt > currentPlaceAt) {
            prefs.edit().putLong("currentPlaceAt", acquiredAt).apply()
        }
    }

    fun saveSettings(settings: WeatherSettings) {
        prefs.edit().putString("settings", settings.toJson().toString()).apply()
    }

    companion object {
        val lock = Any()
    }
}
