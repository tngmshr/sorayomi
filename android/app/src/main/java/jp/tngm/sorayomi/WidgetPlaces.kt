package jp.tngm.sorayomi

import android.app.Activity
import android.app.AlertDialog
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import org.json.JSONArray
import org.json.JSONObject

internal class WidgetPlaces(context: Context) {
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
    fun place(id: Int): WeatherPlace? = selection(id)?.let {
        if (it.isEmpty()) state.place else registered[it] ?: state.place
    }

    fun select(id: Int, placeId: String) {
        prefs.edit().putString("widget:$id", placeId).apply()
    }

    fun remove(ids: IntArray) {
        val edit = prefs.edit()
        for (id in ids) edit.remove("widget:$id")
        edit.apply()
    }

    fun restore(oldIds: IntArray, newIds: IntArray) {
        val selected = oldIds.map { selection(it).orEmpty() }
        val edit = prefs.edit()
        for (id in oldIds) edit.remove("widget:$id")
        newIds.forEachIndexed { index, id -> edit.putString("widget:$id", selected[index]) }
        edit.apply()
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
    private var selected = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val key = AppWidgetManager.EXTRA_APPWIDGET_ID
        val id = intent.getIntExtra(key, AppWidgetManager.INVALID_APPWIDGET_ID)
        val result = Intent().putExtra(key, id)
        setResult(RESULT_CANCELED, result)
        if (AdvancedWidgets.kindOf(this, id) == null) {
            finish()
            return
        }

        val places = WidgetPlaces(this)
        val options = places.registered.entries.toList()
        val ids = listOf("") + options.map { it.key }
        val defaultName = WeatherState(this).place?.name
        val automatic = if (defaultName == null) "起動時の地点" else "起動時の地点（$defaultName）"
        selected = savedInstanceState?.getString("selected") ?: places.selection(id).orEmpty()
        AlertDialog.Builder(this)
            .setTitle(R.string.widget_choose_place)
            .setSingleChoiceItems((listOf(automatic) + options.map { it.value.name }).toTypedArray(),
                ids.indexOf(selected).coerceAtLeast(0)) { _, index -> selected = ids[index] }
            .setPositiveButton(R.string.widget_apply_place) { _, _ ->
                synchronized(WeatherState.lock) {
                    places.select(id, selected)
                    AdvancedWidgets.render(this, id)
                    WeatherWork.configure(this)
                    if (places.place(id) != null) WeatherWork.enqueueRefresh(this, id)
                }
                setResult(RESULT_OK, result)
                finish()
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("selected", selected)
        super.onSaveInstanceState(outState)
    }
}
