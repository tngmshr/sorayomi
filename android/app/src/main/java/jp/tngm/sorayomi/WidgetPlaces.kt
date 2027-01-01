package jp.tngm.sorayomi

import android.app.Activity
import android.app.AlertDialog
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject

internal enum class WidgetTheme(val label: String) { AUTO("自動"), LIGHT("ライト"), DARK("ダーク") }
internal enum class WidgetOpacity(val label: String) { SOLID("不透明"), HALF("半透明"), CLEAR("透明") }
internal data class WidgetAppearance(
    val theme: WidgetTheme = WidgetTheme.AUTO,
    val opacity: WidgetOpacity = WidgetOpacity.SOLID,
    val cat: Boolean = false,
)

internal class WidgetPlaces(context: Context) {
    private val appContext = context.applicationContext
    private val state = WeatherState(context)
    private val prefs = context.getSharedPreferences("widget_places", Context.MODE_PRIVATE)

    val registered: Map<String, WeatherPlace>
        get() = decode(prefs.getString("places", "[]") ?: "[]")

    fun sync(payload: String): Boolean {
        val source = decode(payload)
        if (source.entries.toList() == registered.entries.toList()) return false
        prefs.edit().putString("places", payload).apply()
        return true
    }

    fun selection(id: Int): String? = prefs.getString("widget:$id", null)
    fun resolve(id: Int): ResolvedWidgetPlace? = resolveWidgetPlace(
        selection = selection(id),
        mode = state.widgetLocationMode,
        hasLocationPermission = LocationPermission.hasForeground(appContext),
        currentPlace = state.currentPlace,
        defaultPlace = state.place,
        registered = registered,
    )
    fun place(id: Int): WeatherPlace? = resolve(id)?.place
    fun wantsCurrentLocation(id: Int): Boolean =
        widgetWantsCurrentLocation(selection(id), state.widgetLocationMode)

    fun appearance(id: Int) = WidgetAppearance(
        WidgetTheme.entries.getOrElse(prefs.getInt("theme:$id", 0)) { WidgetTheme.AUTO },
        WidgetOpacity.entries.getOrElse(prefs.getInt("opacity:$id", 0)) { WidgetOpacity.SOLID },
        prefs.getBoolean("cat:$id", false),
    )

    fun select(id: Int, placeId: String, appearance: WidgetAppearance) = prefs.edit()
        .putString("widget:$id", placeId).putInt("theme:$id", appearance.theme.ordinal)
        .putInt("opacity:$id", appearance.opacity.ordinal).putBoolean("cat:$id", appearance.cat).apply()

    fun remove(ids: IntArray) {
        val edit = prefs.edit()
        for (id in ids) edit.remove("widget:$id").remove("theme:$id").remove("opacity:$id").remove("cat:$id")
        edit.apply()
    }

    fun restore(oldIds: IntArray, newIds: IntArray) {
        val saved = oldIds.map { selection(it).orEmpty() to appearance(it) }
        remove(oldIds)
        for ((id, config) in newIds.zip(saved)) select(id, config.first, config.second)
    }

    private fun decode(payload: String): Map<String, WeatherPlace> {
        val array = JSONArray(payload)
        return buildMap {
            for (index in 0 until array.length()) {
                val entry = array.getJSONObject(index)
                val id = entry.getString("id")
                require(id.isNotBlank() && id.length <= 100)
                put(id, WeatherPlace.fromJson(entry))
            }
        }
    }
}

class WidgetPlaceActivity : Activity() {
    private lateinit var place: Spinner
    private lateinit var theme: Spinner
    private lateinit var opacity: Spinner
    private lateinit var cat: CheckBox

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val key = AppWidgetManager.EXTRA_APPWIDGET_ID
        val id = intent.getIntExtra(key, AppWidgetManager.INVALID_APPWIDGET_ID)
        val result = Intent().putExtra(key, id)
        setResult(RESULT_CANCELED, result)
        val kind = AdvancedWidgets.kindOf(this, id)
        if (kind == null) {
            finish()
            return
        }

        val places = WidgetPlaces(this)
        val state = WeatherState(this)
        val options = places.registered.entries.toList()
        val ids = listOf(WIDGET_PLACE_AUTO, WIDGET_PLACE_CURRENT, WIDGET_PLACE_DEFAULT) + options.map { it.key }
        val modeLabel = if (state.widgetLocationMode == WidgetLocationMode.CURRENT) "現在地" else "起動時の地点"
        val followApp = "アプリの設定に合わせる（$modeLabel）"
        val defaultName = state.place?.name
        val defaultLabel = if (defaultName == null) "起動時の地点" else "起動時の地点（$defaultName）"
        val appearance = places.appearance(id)
        val padding = (24 * resources.displayMetrics.density).toInt()
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding / 2, padding, 0)
        }
        place = addChoice(
            panel,
            "地点",
            listOf(followApp, "現在地", defaultLabel) + options.map { it.value.name },
            savedInstanceState?.getInt("place") ?: ids.indexOf(places.selection(id).orEmpty()).coerceAtLeast(0),
        )
        opacity = addChoice(panel, "背景の透明度", WidgetOpacity.entries.map { it.label },
            savedInstanceState?.getInt("opacity") ?: appearance.opacity.ordinal)
        theme = addChoice(panel, "配色", WidgetTheme.entries.map { it.label },
            savedInstanceState?.getInt("theme") ?: appearance.theme.ordinal)
        cat = CheckBox(this).apply {
            text = "猫を表示する"
            isChecked = savedInstanceState?.getBoolean("cat") ?: appearance.cat
        }
        if (kind.isSmall) panel.addView(cat)
        AlertDialog.Builder(this)
            .setTitle(R.string.widget_configure)
            .setView(ScrollView(this).apply { addView(panel) })
            .setPositiveButton(R.string.widget_apply_place) { _, _ ->
                synchronized(WeatherState.lock) {
                    places.select(id, ids[place.selectedItemPosition], WidgetAppearance(
                        WidgetTheme.entries[theme.selectedItemPosition],
                        WidgetOpacity.entries[opacity.selectedItemPosition], cat.isChecked,
                    ))
                    AdvancedWidgets.render(this, id)
                    WeatherWork.configure(this)
                    if (places.place(id) != null || (places.wantsCurrentLocation(id) && LocationPermission.hasForeground(this))) {
                        WeatherWork.enqueueRefresh(this, id)
                    }
                }
                setResult(RESULT_OK, result)
                finish()
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        if (::place.isInitialized) {
            outState.putInt("place", place.selectedItemPosition)
            outState.putInt("theme", theme.selectedItemPosition)
            outState.putInt("opacity", opacity.selectedItemPosition)
            outState.putBoolean("cat", cat.isChecked)
        }
        super.onSaveInstanceState(outState)
    }

    private fun addChoice(panel: LinearLayout, label: String, choices: List<String>, selection: Int): Spinner {
        val spinner = Spinner(this).apply {
            id = android.view.View.generateViewId()
            adapter = ArrayAdapter(this@WidgetPlaceActivity, android.R.layout.simple_spinner_item, choices).apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
            setSelection(selection.coerceIn(choices.indices))
        }
        panel.addView(TextView(this).apply { text = label; labelFor = spinner.id })
        panel.addView(spinner)
        return spinner
    }
}
