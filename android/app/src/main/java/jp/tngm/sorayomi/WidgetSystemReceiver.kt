package jp.tngm.sorayomi

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.time.Duration

class WidgetSystemReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action !in ACTIONS) return
        synchronized(WeatherState.lock) {
            val state = WeatherState(context)
            val hasWidgets = AdvancedWidgets.hasWidgets(context)
            val activeNotifications = state.place != null && state.settings.enabled
            if (!hasWidgets && !activeNotifications) return
            if (hasWidgets) AdvancedWidgets.renderAll(context)
            val refresh = action == Intent.ACTION_BOOT_COMPLETED ||
                action == Intent.ACTION_MY_PACKAGE_REPLACED ||
                AdvancedWidgets.hasStaleForecast(context, System.currentTimeMillis(), Duration.ofMinutes(25).toMillis())
            WeatherWork.configure(context, refresh = refresh)
        }
    }

    private companion object {
        val ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
        )
    }
}
