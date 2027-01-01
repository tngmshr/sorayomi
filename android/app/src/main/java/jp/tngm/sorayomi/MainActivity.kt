package jp.tngm.sorayomi

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.os.PowerManager
import android.provider.Settings
import android.webkit.CookieManager
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebViewAssetLoader
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.time.Duration

class MainActivity : ComponentActivity() {
    private lateinit var root: FrameLayout
    private lateinit var webView: WebView
    private val locationCallbacks = mutableListOf<Pair<String, GeolocationPermissions.Callback>>()
    private val popups = mutableSetOf<WebView>()
    private var checkingBack = false
    private var askingNotifications = false
    private var notificationPermission: String? = null
    private var widgetLocationPermission: String? = null
    private var widgetTab: Pair<String, String>? = null
    private var pageReady = false
    private val weatherState by lazy { WeatherState(applicationContext) }
    private val requestNotificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        askingNotifications = false
        updateNotificationPermission()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (BuildConfig.DEBUG) WebView.setWebContentsDebuggingEnabled(true)

        root = FrameLayout(this)
        webView = WebView(this)
        root.addView(webView, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val padding = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime()
            )
            view.setPadding(padding.left, padding.top, padding.right, padding.bottom)
            WindowInsetsCompat.CONSUMED
        }
        setContentView(root)
        WeatherNotifications.createChannels(this)
        configureWebView()
        applyTheme()
        readWidgetTab(intent)
        webView.loadUrl(APP_URL)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (checkingBack) return
                checkingBack = true
                webView.evaluateJavascript("window.sorayomiBack?.() === true") { result ->
                    checkingBack = false
                    if (result == "true" || isFinishing || isDestroyed) return@evaluateJavascript
                    finish()
                }
            }
        })
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        val assets = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            setGeolocationEnabled(true)
            setSupportMultipleWindows(true)
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_NO_CACHE
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, false)
        webView.addJavascriptInterface(WeatherBridge(), "SorayomiAndroid")
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val uri = request.url
                // ブリッジのある WebView には同梱したページだけを表示する。
                if (request.isForMainFrame && !isAppDocument(uri)) return emptyResponse(403, "Forbidden")
                if (uri.host != APP_HOST) return null
                val response = assets.shouldInterceptRequest(uri) ?: return emptyResponse(404, "Not Found")
                if (isAppDocument(uri)) {
                    response.responseHeaders = response.responseHeaders.orEmpty() + ("Content-Security-Policy" to PAGE_POLICY)
                }
                return response
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (!request.isForMainFrame) return true
                if (isAppDocument(request.url)) return false
                openExternal(request.url)
                return true
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (isAppDocument(Uri.parse(url))) {
                    pageReady = true
                    applyTheme()
                    openWidgetTab()
                }
            }
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onGeolocationPermissionsShowPrompt(origin: String, callback: GeolocationPermissions.Callback) {
                val uri = Uri.parse(origin)
                if (!isAppOrigin(uri) || !isAppDocument(webView.url?.let(Uri::parse))) {
                    callback.invoke(origin, false, false)
                    return
                }
                if (hasLocationPermission()) {
                    callback.invoke(origin, true, false)
                    return
                }
                locationCallbacks += origin to callback
                if (locationCallbacks.size == 1) {
                    requestPermissions(
                        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                        LOCATION_REQUEST
                    )
                }
            }

            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean {
                if (!isUserGesture || !isAppDocument(view.url?.let(Uri::parse))) return false
                val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
                transport.webView = externalPopup()
                resultMsg.sendToTarget()
                return true
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == WIDGET_LOCATION_REQUEST) {
            notifyWidgetLocationPermissionChanged()
            return
        }
        if (requestCode != LOCATION_REQUEST) return
        val callbacks = locationCallbacks.toList()
        locationCallbacks.clear()
        val granted = hasLocationPermission()
        callbacks.forEach { (origin, callback) -> callback.invoke(origin, granted, false) }
        notifyWidgetLocationPermissionChanged()
    }

    private fun hasLocationPermission(): Boolean = LocationPermission.hasForeground(this)

    private fun notifyWidgetLocationPermissionChanged() {
        val current = LocationPermission.state(this)
        val changed = widgetLocationPermission != current
        widgetLocationPermission = current
        if (changed) {
            synchronized(WeatherState.lock) {
                AdvancedWidgets.renderAll(this)
                WeatherWork.configure(this)
                if (current != "none" && AdvancedWidgets.hasCurrentLocationWidget(this)) {
                    WeatherWork.enqueueRefresh(this)
                }
            }
        }
        if (isAppDocument(webView.url?.let(Uri::parse))) {
            webView.evaluateJavascript("window.sorayomiNotificationPermissionChanged?.()", null)
        }
    }

    override fun onResume() {
        super.onResume()
        updateNotificationPermission()
        val currentLoc = LocationPermission.state(this)
        val locChanged = widgetLocationPermission != null && widgetLocationPermission != currentLoc
        widgetLocationPermission = currentLoc
        synchronized(WeatherState.lock) {
            if (locChanged) AdvancedWidgets.renderAll(this)
            if (AdvancedWidgets.hasWidgets(this)) {
                WeatherWork.configure(this)
                val needsCurrentFetch = currentLoc != "none" &&
                    AdvancedWidgets.hasCurrentLocationWidget(this) &&
                    (locChanged || weatherState.currentPlace == null)
                if (needsCurrentFetch ||
                    AdvancedWidgets.hasStaleForecast(this, System.currentTimeMillis(), Duration.ofMinutes(15).toMillis())
                ) {
                    WeatherWork.enqueueRefresh(this)
                }
            }
        }
    }

    private fun notificationPermissionState(): String {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            return if (weatherState.prefs.getBoolean("notificationAsked", false)) "denied" else "required"
        }
        return if (getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled()) "granted" else "blocked"
    }

    private fun updateNotificationPermission() {
        val current = notificationPermissionState()
        if (current != notificationPermission && current == "granted" && weatherState.settings.enabled) {
            synchronized(WeatherState.lock) { WeatherWork.configure(this, refresh = true) }
        }
        notificationPermission = current
        if (isAppDocument(webView.url?.let(Uri::parse))) {
            webView.evaluateJavascript("window.sorayomiNotificationPermissionChanged?.()", null)
        }
    }

    private fun requestWeatherNotifications() {
        if (Build.VERSION.SDK_INT < 33 || askingNotifications ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        askingNotifications = true
        weatherState.prefs.edit().putBoolean("notificationAsked", true).apply()
        requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun externalPopup(): WebView {
        val popup = WebView(this)
        popups += popup
        popup.settings.allowFileAccess = false
        popup.settings.allowContentAccess = false
        popup.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (request.isForMainFrame) forwardPopup(popup, request.url)
                return true
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                if (request.isForMainFrame) runOnUiThread { forwardPopup(popup, request.url) }
                return emptyResponse(204, "No Content")
            }
        }
        return popup
    }

    private fun forwardPopup(view: WebView, uri: Uri) {
        if (uri.scheme == "about") return
        if (popups.remove(view)) {
            openExternal(uri)
            window.decorView.post { view.destroy() }
        }
    }

    private fun openExternal(uri: Uri) {
        if (uri.scheme !in listOf("http", "https") || uri.host.isNullOrBlank() || uri.host == APP_HOST) return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.browser_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applyTheme()
        ViewCompat.requestApplyInsets(root)
        synchronized(WeatherState.lock) { AdvancedWidgets.renderAll(this) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        readWidgetTab(intent)
        openWidgetTab()
    }

    private fun readWidgetTab(intent: Intent) {
        val tab = intent.getStringExtra(WIDGET_TAB)
        val place = intent.getStringExtra(WIDGET_PLACE).orEmpty()
        widgetTab = if (tab != null && tab in setOf("now", "week", "radar") && place.length <= 100) tab to place else null
    }

    private fun openWidgetTab() {
        if (!pageReady || !isAppDocument(Uri.parse(webView.url.orEmpty()))) return
        val (tab, place) = widgetTab ?: return
        widgetTab = null
        webView.evaluateJavascript("window.sorayomiOpenWidget?.(${JSONObject.quote(tab)}, ${JSONObject.quote(place)})", null)
    }

    private fun applyTheme() {
        val dark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val background = getColor(R.color.window_background)
        root.setBackgroundColor(background)
        webView.setBackgroundColor(background)
        WindowCompat.getInsetsController(window, root).apply {
            isAppearanceLightStatusBars = !dark
            isAppearanceLightNavigationBars = !dark
        }
        if (isAppDocument(webView.url?.let(Uri::parse))) {
            val theme = if (dark) "dark" else "light"
            webView.evaluateJavascript("document.documentElement.dataset.theme = '$theme'", null)
        }
    }

    override fun onDestroy() {
        locationCallbacks.forEach { (origin, callback) -> callback.invoke(origin, false, false) }
        locationCallbacks.clear()
        popups.forEach { it.destroy() }
        popups.clear()
        root.removeView(webView)
        webView.removeJavascriptInterface("SorayomiAndroid")
        webView.destroy()
        super.onDestroy()
    }

    private inner class WeatherBridge {
        @JavascriptInterface
        fun share(text: String) {
            if (text.isBlank() || text.length > 100_000) return
            runOnUiThread {
                if (isFinishing || isDestroyed || !isAppDocument(webView.url?.let(Uri::parse))) return@runOnUiThread
                val send = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, text)
                }
                startActivity(Intent.createChooser(send, getString(R.string.share_title)))
            }
        }

        @JavascriptInterface
        fun appVersion(): String = BuildConfig.VERSION_NAME

        @JavascriptInterface
        fun setDefaultPlace(payload: String): Boolean {
            if (payload.length > 4096) return false
            val place = if (payload == "null") null else
                runCatching { WeatherPlace.fromJson(JSONObject(payload)) }.getOrNull() ?: return false
            synchronized(WeatherState.lock) {
                if (place != weatherState.place) weatherState.savePlace(place)
                AdvancedWidgets.renderAll(this@MainActivity)
                WeatherWork.configure(this@MainActivity, refresh = true)
            }
            return true
        }

        @JavascriptInterface
        fun setPlaces(payload: String): Boolean {
            if (payload.length > 256_000) return false
            val context = this@MainActivity
            return synchronized(WeatherState.lock) {
                val before = AdvancedWidgets.targets(context)
                val changed = runCatching { WidgetPlaces(context).sync(payload) }.getOrElse { return@synchronized false }
                if (changed) {
                    val after = AdvancedWidgets.targets(context)
                    if (before != after) {
                        AdvancedWidgets.renderAll(context)
                        WeatherWork.configure(context, refresh = after.isNotEmpty())
                    }
                }
                true
            }
        }

        @JavascriptInterface
        fun getWeatherSettings(): String = weatherState.settings.toJson()
            .put("permission", notificationPermissionState())
            .put("blockedChannels", JSONArray(WeatherNotifications.blockedChannels(this@MainActivity)))
            .toString()

        @JavascriptInterface
        fun setShowCat(enabled: Boolean) = synchronized(WeatherState.lock) {
            if (weatherState.showCat == enabled) return@synchronized
            weatherState.showCat = enabled
            AdvancedWidgets.renderAll(this@MainActivity)
        }

        @JavascriptInterface
        fun setWeatherSettings(payload: String): Boolean {
            if (payload.length > 1024) return false
            val json = runCatching { JSONObject(payload) }.getOrNull() ?: return false
            val settings = runCatching { WeatherSettings.fromJson(json) }.getOrNull() ?: return false
            val enabled = synchronized(WeatherState.lock) {
                val before = weatherState.settings
                val next = if (json.has("umbrella")) settings else settings.copy(umbrella = before.umbrella)
                if (before == next) return true
                weatherState.saveSettings(next)
                WeatherWork.configure(this@MainActivity, refresh = next.enabled)
                (next.warnings && !before.warnings) || (next.rain && !before.rain) ||
                    (next.morning && !before.morning) || (next.umbrella && !before.umbrella)
            }
            if (enabled) runOnUiThread {
                if (!isFinishing && !isDestroyed) requestWeatherNotifications()
            }
            return true
        }

        @JavascriptInterface
        fun openNotificationSettings() {
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
            }
        }

        @JavascriptInterface
        fun isBatteryOptimizationIgnored(): Boolean =
            getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) == true

        @JavascriptInterface
        fun openBatteryOptimizationSettings() {
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                try {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                } catch (_: ActivityNotFoundException) {
                    try {
                        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
                    } catch (_: ActivityNotFoundException) {
                        Toast.makeText(this@MainActivity, R.string.browser_unavailable, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

        @JavascriptInterface
        fun setCurrentPlace(payload: String): Boolean {
            if (payload.length > 4096 || payload == "null") return false
            val incoming = runCatching { WeatherPlace.fromJson(JSONObject(payload)) }.getOrNull() ?: return false
            val context = this@MainActivity
            return synchronized(WeatherState.lock) {
                val now = System.currentTimeMillis()
                val prev = weatherState.currentPlace
                val moved = shouldUpdateCurrentCoordinates(prev, incoming.lat, incoming.lon)
                val incomingResolved = incoming.office != null || incoming.code != null || incoming.name.trim() != "現在地"
                val hasCurrentWidget = AdvancedWidgets.hasCurrentLocationWidget(context)
                if (moved) {
                    weatherState.saveCurrentPlace(context, incoming, now, areaResolved = incomingResolved)
                    if (hasCurrentWidget) {
                        AdvancedWidgets.renderAll(context)
                        WeatherWork.configure(context, refresh = true)
                    }
                } else if (prev != null) {
                    val merged = WeatherPlace(
                        name = if (incoming.name.trim() != "現在地") incoming.name else prev.name,
                        lat = prev.lat,
                        lon = prev.lon,
                        office = incoming.office ?: prev.office,
                        class10 = incoming.class10 ?: prev.class10,
                        code = incoming.code ?: prev.code,
                    )
                    val areaChanged = merged != prev
                    if (areaChanged) {
                        val resolved = weatherState.currentPlaceAreaResolved || incomingResolved
                        weatherState.saveCurrentPlace(context, merged, maxOf(now, weatherState.currentPlaceAt), areaResolved = resolved)
                        if (hasCurrentWidget) {
                            AdvancedWidgets.renderAll(context)
                            if (merged.warningArea != prev.warningArea) {
                                WeatherWork.configure(context, refresh = true)
                            }
                        }
                    } else {
                        weatherState.touchCurrentPlaceAt(now)
                    }
                }
                true
            }
        }

        @JavascriptInterface
        fun getWidgetLocation(): String = JSONObject()
            .put("mode", weatherState.widgetLocationMode.wire)
            .put("permission", LocationPermission.state(this@MainActivity))
            .put("updatedAt", weatherState.currentPlaceAt)
            .toString()

        @JavascriptInterface
        fun setWidgetLocation(mode: String): Boolean {
            if (mode != WidgetLocationMode.CURRENT.wire && mode != WidgetLocationMode.DEFAULT.wire) return false
            val context = this@MainActivity
            synchronized(WeatherState.lock) {
                val next = WidgetLocationMode.fromWire(mode)
                weatherState.widgetLocationMode = next
                AdvancedWidgets.renderAll(context)
                WeatherWork.configure(context)
                if (AdvancedWidgets.hasWidgets(context)) WeatherWork.enqueueRefresh(context)
            }
            return true
        }

        @JavascriptInterface
        fun requestWidgetLocationPermission() {
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (LocationPermission.hasForeground(this@MainActivity)) {
                    notifyWidgetLocationPermissionChanged()
                    return@runOnUiThread
                }
                val asked = weatherState.prefs.getBoolean("widgetLocationAsked", false)
                val showRationale = shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_COARSE_LOCATION) ||
                    shouldShowRequestPermissionRationale(Manifest.permission.ACCESS_FINE_LOCATION)
                if (asked && !showRationale) {
                    openAppDetailsSettings()
                    return@runOnUiThread
                }
                weatherState.prefs.edit().putBoolean("widgetLocationAsked", true).apply()
                requestPermissions(
                    arrayOf(Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION),
                    WIDGET_LOCATION_REQUEST,
                )
            }
        }

        @JavascriptInterface
        fun openLocationPermissionSettings() {
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                openAppDetailsSettings()
            }
        }

        @JavascriptInterface
        fun refreshWeatherWidget(): String = synchronized(WeatherState.lock) {
            val needsCurrent = AdvancedWidgets.hasCurrentLocationWidget(this@MainActivity) &&
                LocationPermission.hasForeground(this@MainActivity)
            if (AdvancedWidgets.targets(this@MainActivity).isEmpty() && !needsCurrent) {
                return@synchronized if (AdvancedWidgets.hasWidgets(this@MainActivity)) "noPlace" else "noWidget"
            }
            WeatherWork.enqueueRefresh(this@MainActivity, manual = true)
            "queued"
        }
    }

    private fun openAppDetailsSettings() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.browser_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun isAppOrigin(uri: Uri?): Boolean =
        uri != null && uri.scheme == "https" && uri.host == APP_HOST && uri.userInfo == null &&
            (uri.port == -1 || uri.port == 443)

    private fun isAppDocument(uri: Uri?): Boolean = isAppOrigin(uri) && uri?.encodedPath == APP_PATH

    private fun emptyResponse(status: Int, reason: String): WebResourceResponse =
        WebResourceResponse("text/plain", "UTF-8", status, reason, emptyMap(), ByteArrayInputStream(ByteArray(0)))

    private companion object {
        const val APP_HOST = "appassets.androidplatform.net"
        const val APP_PATH = "/assets/www/index.html"
        const val APP_URL = "https://$APP_HOST$APP_PATH"
        const val LOCATION_REQUEST = 10
        const val WIDGET_LOCATION_REQUEST = 11
        const val PAGE_POLICY = "base-uri 'none'; object-src 'none'; frame-src 'none'; form-action 'none'; " +
            "script-src 'self'; " +
            "connect-src 'self' https://api.open-meteo.com https://air-quality-api.open-meteo.com " +
            "https://www.jma.go.jp https://mreversegeocoder.gsi.go.jp https://msearch.gsi.go.jp https://api.github.com; " +
            "style-src 'self' 'unsafe-inline'; " +
            "img-src 'self' data: https://www.jma.go.jp https://cyberjapandata.gsi.go.jp https://tile.openstreetmap.jp"
    }
}
