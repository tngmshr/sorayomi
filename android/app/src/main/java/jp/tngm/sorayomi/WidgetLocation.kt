package jp.tngm.sorayomi

import android.Manifest
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.HandlerThread
import android.os.SystemClock
import android.util.AtomicFile
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.round
import kotlin.math.sin
import kotlin.math.sqrt

internal const val WIDGET_PLACE_AUTO = ""
internal const val WIDGET_PLACE_CURRENT = "@current"
internal const val WIDGET_PLACE_DEFAULT = "@default"
internal const val CURRENT_LOCATION_MOVE_THRESHOLD_METERS = 1_000.0
internal val CURRENT_LOCATION_MAX_LAST_KNOWN_AGE_MS = TimeUnit.MINUTES.toMillis(10)
internal val CURRENT_LOCATION_TIMEOUT_MS = TimeUnit.SECONDS.toMillis(15)
internal val AREA_JSON_CACHE_TTL_MS = TimeUnit.DAYS.toMillis(7)

internal enum class WidgetLocationMode(val wire: String) {
    CURRENT("current"),
    DEFAULT("default");

    companion object {
        fun fromWire(value: String?): WidgetLocationMode =
            if (value == DEFAULT.wire) DEFAULT else CURRENT
    }
}

internal data class ResolvedWidgetPlace(
    val place: WeatherPlace,
    val isCurrentLocation: Boolean,
)

internal data class JmaDistrict(
    val office: String,
    val class10: String?,
)

internal data class ResolvedJmaArea(
    val name: String,
    val office: String?,
    val class10: String?,
    val code: String?,
    val ambiguous: Boolean,
)

internal fun widgetWantsCurrentLocation(selection: String?, mode: WidgetLocationMode): Boolean {
    val sel = selection.orEmpty()
    return sel == WIDGET_PLACE_CURRENT || (sel == WIDGET_PLACE_AUTO && mode == WidgetLocationMode.CURRENT)
}

internal fun resolveWidgetPlace(
    selection: String?,
    mode: WidgetLocationMode,
    hasLocationPermission: Boolean,
    currentPlace: WeatherPlace?,
    defaultPlace: WeatherPlace?,
    registered: Map<String, WeatherPlace>,
): ResolvedWidgetPlace? {
    val sel = selection.orEmpty()
    fun currentOrDefault(): ResolvedWidgetPlace? =
        if (hasLocationPermission && currentPlace != null) ResolvedWidgetPlace(currentPlace, isCurrentLocation = true)
        else defaultPlace?.let { ResolvedWidgetPlace(it, isCurrentLocation = false) }
    return when (sel) {
        WIDGET_PLACE_AUTO -> if (mode == WidgetLocationMode.CURRENT) {
            currentOrDefault()
        } else {
            defaultPlace?.let { ResolvedWidgetPlace(it, isCurrentLocation = false) }
        }
        WIDGET_PLACE_CURRENT -> currentOrDefault()
        WIDGET_PLACE_DEFAULT -> defaultPlace?.let { ResolvedWidgetPlace(it, isCurrentLocation = false) }
        else -> (registered[sel] ?: defaultPlace)?.let { ResolvedWidgetPlace(it, isCurrentLocation = false) }
    }
}

internal fun formatWidgetPlaceName(
    placeName: String,
    isCurrentLocation: Boolean,
    compact: Boolean = false,
): String {
    if (!isCurrentLocation) return placeName
    val trimmed = placeName.trim()
    val unwrapped = Regex("^現在地[（(](.+)[）)]$").matchEntire(trimmed)?.groupValues?.get(1)?.trim() ?: trimmed
    val clean = unwrapped.removePrefix("現在地 ").removePrefix("現在地").trim()
    if (clean.isEmpty()) return "現在地"
    return if (compact) "📍$clean" else "現在地 $clean"
}

internal fun roundCoord4(value: Double): Double = round(value * 10_000.0) / 10_000.0

internal fun formatCoord4(value: Double): String = String.format(Locale.US, "%.4f", roundCoord4(value))

internal fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val rad = PI / 180.0
    val sinLat = sin((lat2 - lat1) * rad / 2.0)
    val sinLon = sin((lon2 - lon1) * rad / 2.0)
    val chord = sinLat * sinLat + cos(lat1 * rad) * cos(lat2 * rad) * sinLon * sinLon
    return 12_742_000.0 * asin(sqrt(chord.coerceIn(0.0, 1.0)))
}

internal fun shouldUpdateCurrentCoordinates(
    previous: WeatherPlace?,
    newLat: Double,
    newLon: Double,
): Boolean = previous == null || distanceMeters(previous.lat, previous.lon, newLat, newLon) >= CURRENT_LOCATION_MOVE_THRESHOLD_METERS

internal fun isFreshLastKnownLocation(
    lat: Double,
    lon: Double,
    timeMs: Long,
    nowMs: Long,
    maxAgeMs: Long = CURRENT_LOCATION_MAX_LAST_KNOWN_AGE_MS,
): Boolean = lat.isFinite() && lon.isFinite() &&
    lat in -90.0..90.0 && lon in -180.0..180.0 &&
    timeMs > 0L && nowMs - timeMs in 0L..maxAgeMs

internal fun isPlaceKeyReferenced(
    key: String,
    defaultPlace: WeatherPlace?,
    currentPlace: WeatherPlace?,
    registered: Collection<WeatherPlace>,
): Boolean = defaultPlace?.key == key ||
    currentPlace?.key == key ||
    registered.any { it.key == key }

internal fun isAreaCacheFresh(nowMs: Long, savedAtMs: Long): Boolean =
    savedAtMs > 0L && nowMs - savedAtMs in 0L..AREA_JSON_CACHE_TTL_MS

internal fun warningAreaCodes(class20s: JSONObject, muni: String): List<String> {
    val trimmed = muni.trim()
    if (trimmed.isEmpty() || trimmed.length > 5 || !trimmed.all { it in '0'..'9' }) return emptyList()
    val m5 = trimmed.padStart(5, '0')
    val n = m5.toInt()
    // 政令市で区のコードが見つからないときは、市のコードも照合する。
    val candidates = linkedSetOf(
        m5,
        (n - n % 10).toString().padStart(5, '0'),
        (n - n % 100).toString().padStart(5, '0'),
    )
    for (candidate in candidates) {
        val exact = candidate + "00"
        if (candidate == m5 && class20s.has(exact)) return listOf(exact)
        val matches = buildList {
            val keys = class20s.keys()
            while (keys.hasNext()) {
                val code = keys.next()
                if (code.startsWith(candidate)) add(code)
            }
        }.sorted()
        if (matches.isNotEmpty()) return matches
    }
    return emptyList()
}

internal fun jmaForecastArea(area: JSONObject, code: String): JmaDistrict? {
    val class20s = area.optJSONObject("class20s") ?: return null
    val class15s = area.optJSONObject("class15s")
    val class10s = area.optJSONObject("class10s")
    val offices = area.optJSONObject("offices")
    var parent = class20s.optJSONObject(code)?.optString("parent").orEmpty()
    var class10: String? = null
    repeat(4) {
        if (parent.isEmpty()) return null
        if (offices?.has(parent) == true) return JmaDistrict(parent, class10)
        if (class10s?.has(parent) == true) class10 = parent
        parent = (class15s?.optJSONObject(parent) ?: class10s?.optJSONObject(parent))
            ?.optString("parent").orEmpty()
    }
    return null
}

internal fun extractCommonMunicipalityName(names: List<String>): String? {
    if (names.isEmpty()) return null
    val cleaned = names.map { it.trim() }.filter { it.isNotEmpty() }
    if (cleaned.isEmpty()) return null
    var prefix = cleaned.first()
    for (name in cleaned.drop(1)) {
        val limit = minOf(prefix.length, name.length)
        var i = 0
        while (i < limit && prefix[i] == name[i]) i++
        prefix = prefix.substring(0, i)
        if (prefix.isEmpty()) return null
    }
    val endIndex = prefix.indexOfLast { it == '市' || it == '区' || it == '町' || it == '村' }
    if (endIndex < 1) return null
    return prefix.substring(0, endIndex + 1).trim().takeIf { it.length >= 2 }
}

internal fun resolveJmaAreaFromJson(area: JSONObject, muni: String?): ResolvedJmaArea {
    val codeInput = muni?.trim().orEmpty()
    if (codeInput.isEmpty()) return ResolvedJmaArea("現在地", null, null, null, ambiguous = false)
    val class20s = area.optJSONObject("class20s") ?: return ResolvedJmaArea("現在地", null, null, null, ambiguous = false)
    val codes = warningAreaCodes(class20s, codeInput)
    if (codes.isEmpty()) return ResolvedJmaArea("現在地", null, null, null, ambiguous = false)
    if (codes.size == 1) {
        val code = codes.first()
        val district = jmaForecastArea(area, code)
        if (district != null) {
            val name = class20s.optJSONObject(code)?.optString("name")?.trim()?.takeIf(String::isNotEmpty) ?: "現在地"
            return ResolvedJmaArea(name, district.office, district.class10, code, ambiguous = false)
        }
    }
    val names = codes.mapNotNull {
        class20s.optJSONObject(it)?.optString("name")?.trim()?.takeIf(String::isNotEmpty)
    }
    val name = extractCommonMunicipalityName(names) ?: "現在地"
    return ResolvedJmaArea(name, null, null, null, ambiguous = true)
}

internal object LocationPermission {
    fun hasForeground(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun hasBackground(context: Context): Boolean =
        hasForeground(context) &&
            context.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun state(context: Context): String = when {
        hasBackground(context) -> "always"
        hasForeground(context) -> "foreground"
        else -> "none"
    }
}

internal data class AcquiredLocation(val lat: Double, val lon: Double, val timeMs: Long)

internal object NativeLocationFetcher {
    private fun isAppInForeground(): Boolean {
        val info = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(info)
        return info.importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    @SuppressLint("MissingPermission")
    fun fetch(context: Context): AcquiredLocation? {
        if (!LocationPermission.hasForeground(context)) return null
        if (!LocationPermission.hasBackground(context) && !isAppInForeground()) return null
        val manager = context.getSystemService(LocationManager::class.java) ?: return null
        val providers = buildList {
            add(LocationManager.NETWORK_PROVIDER)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(LocationManager.FUSED_PROVIDER)
            add(LocationManager.GPS_PROVIDER)
        }.filter { provider ->
            runCatching { manager.isProviderEnabled(provider) }.getOrDefault(false)
        }
        if (providers.isEmpty()) return null

        val nowMs = System.currentTimeMillis()
        for (provider in providers) {
            val last = runCatching { manager.getLastKnownLocation(provider) }.getOrNull() ?: continue
            if (isFreshLastKnownLocation(last.latitude, last.longitude, last.time, nowMs)) {
                return AcquiredLocation(roundCoord4(last.latitude), roundCoord4(last.longitude), last.time)
            }
        }

        val deadline = SystemClock.elapsedRealtime() + CURRENT_LOCATION_TIMEOUT_MS
        for (provider in providers) {
            val remainingMs = deadline - SystemClock.elapsedRealtime()
            if (remainingMs <= 0L) break
            val location = requestSingle(manager, provider, remainingMs) ?: continue
            val timeMs = if (location.time > 0L) location.time else System.currentTimeMillis()
            if (location.latitude.isFinite() && location.longitude.isFinite() &&
                location.latitude in -90.0..90.0 && location.longitude in -180.0..180.0
            ) {
                return AcquiredLocation(roundCoord4(location.latitude), roundCoord4(location.longitude), timeMs)
            }
        }
        return null
    }

    @SuppressLint("MissingPermission")
    private fun requestSingle(manager: LocationManager, provider: String, timeoutMs: Long): Location? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val latch = CountDownLatch(1)
            val signal = CancellationSignal()
            var result: Location? = null
            return try {
                manager.getCurrentLocation(
                    provider,
                    signal,
                    { command -> command.run() },
                    { location ->
                        result = location
                        latch.countDown()
                    },
                )
                latch.await(timeoutMs, TimeUnit.MILLISECONDS)
                result
            } catch (_: Exception) {
                null
            } finally {
                signal.cancel()
            }
        }
        val thread = HandlerThread("sorayomi-location")
        thread.start()
        val latch = CountDownLatch(1)
        var result: Location? = null
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                result = location
                runCatching { manager.removeUpdates(this) }
                latch.countDown()
            }

            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
            override fun onProviderEnabled(provider: String) = Unit
            override fun onProviderDisabled(provider: String) = Unit
        }
        return try {
            manager.requestLocationUpdates(provider, 0L, 0f, listener, thread.looper)
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
            result
        } catch (_: Exception) {
            null
        } finally {
            runCatching { manager.removeUpdates(listener) }
            thread.quitSafely()
        }
    }
}

internal sealed class AreaResolutionResult {
    data class Resolved(val place: WeatherPlace) : AreaResolutionResult()
    data object Failed : AreaResolutionResult()
}

internal object NativeAreaResolver {
    private const val AREA_JSON_URL = "https://www.jma.go.jp/bosai/common/const/area.json"
    private const val REVERSE_GEOCODER_URL = "https://mreversegeocoder.gsi.go.jp/reverse-geocoder/LonLatToAddress"

    private fun areaFile(context: Context): AtomicFile = AtomicFile(File(context.cacheDir, "jma_area.json"))

    private fun isValidAreaJson(json: JSONObject): Boolean =
        json.optJSONObject("class20s") != null && json.optJSONObject("offices") != null

    fun loadAreaJson(context: Context, state: WeatherState): JSONObject {
        val file = areaFile(context)
        val savedAt = state.prefs.getLong("jmaAreaAt", 0L)
        val now = System.currentTimeMillis()
        if (isAreaCacheFresh(now, savedAt) && file.baseFile.isFile) {
            val cached = runCatching {
                file.openRead().use { it.bufferedReader(Charsets.UTF_8).readText() }
            }.getOrNull()?.let { runCatching { JSONObject(it) }.getOrNull() }
            if (cached != null && isValidAreaJson(cached)) return cached
        }
        val raw = WeatherData.get(AREA_JSON_URL, readTimeoutMs = 30_000)
        val parsed = JSONObject(raw)
        if (!isValidAreaJson(parsed)) throw IOException("area.json の形式が不正です")
        runCatching {
            file.baseFile.parentFile?.mkdirs()
            val out = file.startWrite()
            try {
                out.write(raw.toByteArray(Charsets.UTF_8))
                file.finishWrite(out)
                state.prefs.edit().putLong("jmaAreaAt", now).apply()
            } catch (error: Exception) {
                file.failWrite(out)
                throw error
            }
        }
        return parsed
    }

    fun resolve(
        context: Context,
        state: WeatherState,
        lat: Double,
        lon: Double,
        online: Boolean,
    ): AreaResolutionResult {
        if (!online) return AreaResolutionResult.Failed
        val roundedLat = roundCoord4(lat)
        val roundedLon = roundCoord4(lon)
        return runCatching {
            val url = "$REVERSE_GEOCODER_URL?lat=${formatCoord4(roundedLat)}&lon=${formatCoord4(roundedLon)}"
            val rev = JSONObject(WeatherData.get(url))
            val muni = rev.optJSONObject("results")?.optString("muniCd")?.trim().orEmpty()
            if (muni.isEmpty()) {
                return@runCatching AreaResolutionResult.Resolved(
                    WeatherPlace("現在地", roundedLat, roundedLon, null, null, null),
                )
            }
            val area = loadAreaJson(context, state)
            val resolved = resolveJmaAreaFromJson(area, muni)
            AreaResolutionResult.Resolved(
                WeatherPlace(resolved.name, roundedLat, roundedLon, resolved.office, resolved.class10, resolved.code),
            )
        }.getOrElse {
            AreaResolutionResult.Failed
        }
    }
}
