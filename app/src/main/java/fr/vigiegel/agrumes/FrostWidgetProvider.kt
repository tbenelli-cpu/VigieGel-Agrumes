package fr.vigiegel.agrumes

import android.Manifest
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.widget.RemoteViews
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors
import kotlin.math.roundToInt

class FrostWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (id in appWidgetIds) {
            renderCached(context, appWidgetManager, id)
        }
        refreshAsync(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_REFRESH) {
            refreshAsync(context)
        }
    }

    companion object {
        const val ACTION_REFRESH = "fr.vigiegel.agrumes.ACTION_WIDGET_REFRESH"

        fun triggerUpdate(context: Context) {
            val mgr = AppWidgetManager.getInstance(context)
            val ids = mgr.getAppWidgetIds(ComponentName(context, FrostWidgetProvider::class.java))
            if (ids.isNotEmpty()) {
                for (id in ids) renderCached(context, mgr, id)
                refreshAsync(context)
            }
        }

        private fun renderCached(context: Context, mgr: AppWidgetManager, widgetId: Int) {
            val prefs = context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
            val city = prefs.getString("widget_city", prefs.getString("city", "VigieGel")) ?: "VigieGel"
            val minTemp = prefs.getFloat("widget_min_temp", Float.NaN)
            val minHour = prefs.getString("widget_min_hour", "--:--") ?: "--:--"
            val threshold = ((prefs.getFloat("alert_threshold", 2.0f).toDouble() * 10.0).roundToInt() / 10.0)

            val views = RemoteViews(context.packageName, R.layout.widget_frost_2x1)
            views.setTextViewText(R.id.widget_city, city)

            if (!minTemp.isNaN()) {
                val tVal = (minTemp.toDouble() * 10.0).roundToInt() / 10.0
                views.setTextViewText(R.id.widget_temp, String.format(Locale.FRANCE, "%.1f °C", tVal))
                views.setTextViewText(R.id.widget_hour, minHour)

                val bgRes = when {
                    tVal <= threshold -> R.drawable.widget_bg_red
                    tVal <= threshold + 2.0 -> R.drawable.widget_bg_orange
                    else -> R.drawable.widget_bg_green
                }
                views.setInt(R.id.widget_root, "setBackgroundResource", bgRes)
            } else {
                views.setTextViewText(R.id.widget_temp, "--.- °C")
                views.setTextViewText(R.id.widget_hour, "--:--")
                views.setInt(R.id.widget_root, "setBackgroundResource", R.drawable.widget_bg_green)
            }

            val openIntent = Intent(context, MainActivity::class.java)
            val openPi = PendingIntent.getActivity(
                context, 3010, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_root, openPi)

            val refreshIntent = Intent(context, FrostWidgetProvider::class.java).apply {
                action = ACTION_REFRESH
            }
            val refreshPi = PendingIntent.getBroadcast(
                context, 3011, refreshIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_refresh, refreshPi)

            mgr.updateAppWidget(widgetId, views)
        }

        private fun getBestGpsLocation(context: Context): Location? {
            val hasFine = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val hasCoarse = context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            if (!hasFine && !hasCoarse) return null

            val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            var best: Location? = null
            for (provider in listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)) {
                try {
                    val loc = lm.getLastKnownLocation(provider) ?: continue
                    if (best == null || loc.time > best.time) best = loc
                } catch (_: SecurityException) {
                }
            }
            return best
        }

        fun refreshAsync(context: Context) {
            val appCtx = context.applicationContext
            Executors.newSingleThreadExecutor().execute {
                try {
                    val prefs = appCtx.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
                    var lat = prefs.getFloat("lat", 48.6644f).toDouble()
                    var lon = prefs.getFloat("lon", 2.3514f).toDouble()
                    var city = prefs.getString("city", "Mon jardin") ?: "Mon jardin"
                    val offset = ((prefs.getFloat("offset", 0.0f).toDouble() * 10.0).roundToInt() / 10.0)

                    val gpsLoc = getBestGpsLocation(appCtx)
                    if (gpsLoc != null) {
                        lat = gpsLoc.latitude
                        lon = gpsLoc.longitude
                        try {
                            @Suppress("DEPRECATION")
                            val list = Geocoder(appCtx, Locale.getDefault()).getFromLocation(lat, lon, 1)
                            val locality = list?.firstOrNull()?.locality ?: list?.firstOrNull()?.subAdminArea
                            if (!locality.isNullOrBlank()) city = locality
                        } catch (_: Exception) {
                        }
                    }

                    val apiUrl = String.format(
                        Locale.US,
                        "https://api.open-meteo.com/v1/meteofrance?latitude=%.4f&longitude=%.4f" +
                                "&hourly=temperature_2m,wind_speed_10m,cloud_cover&timezone=auto&forecast_days=2",
                        lat, lon
                    )
                    val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 8000
                        readTimeout = 8000
                    }
                    val response = conn.inputStream.bufferedReader().use { it.readText() }
                    val json = JSONObject(response)
                    val hourly = json.getJSONObject("hourly")
                    val times = hourly.getJSONArray("time")
                    val temps = hourly.getJSONArray("temperature_2m")
                    val winds = hourly.getJSONArray("wind_speed_10m")
                    val clouds = hourly.getJSONArray("cloud_cover")

                    val cal = Calendar.getInstance()
                    val nowHour = cal.get(Calendar.HOUR_OF_DAY)
                    val sdfDate = SimpleDateFormat("yyyy-MM-dd", Locale.US)
                    val todayStr = sdfDate.format(cal.time)
                    cal.add(Calendar.DAY_OF_YEAR, 1)
                    val tomorrowStr = sdfDate.format(cal.time)

                    var minPot = Double.MAX_VALUE
                    var minHour = "--:--"

                    for (i in 0 until times.length()) {
                        val tStr = times.getString(i)
                        val hourNum = tStr.substringAfter("T").substringBefore(":").toIntOrNull() ?: 0
                        val inWindow = if (nowHour < 9) {
                            tStr.startsWith(todayStr) && hourNum in nowHour..10
                        } else {
                            (tStr.startsWith(todayStr) && hourNum >= 18) ||
                                    (tStr.startsWith(tomorrowStr) && hourNum <= 10)
                        }

                        if (inWindow && !temps.isNull(i)) {
                            val t2m = temps.getDouble(i) + offset
                            val wind = if (!winds.isNull(i)) winds.getDouble(i) else 10.0
                            val cloud = if (!clouds.isNull(i)) clouds.getDouble(i) else 50.0
                            val clearSky = (100.0 - cloud) / 100.0
                            val calmWind = if (wind < 8.0) (8.0 - wind) / 8.0 else 0.2
                            val potTemp = t2m - (0.6 + 1.6 * clearSky * calmWind)

                            if (potTemp < minPot) {
                                minPot = potTemp
                                minHour = tStr.substringAfter("T")
                            }
                        }
                    }

                    if (minPot != Double.MAX_VALUE) {
                        prefs.edit()
                            .putString("widget_city", city)
                            .putFloat("widget_min_temp", minPot.toFloat())
                            .putString("widget_min_hour", minHour)
                            .apply()

                        val mgr = AppWidgetManager.getInstance(appCtx)
                        val ids = mgr.getAppWidgetIds(ComponentName(appCtx, FrostWidgetProvider::class.java))
                        for (id in ids) {
                            renderCached(appCtx, mgr, id)
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }
    }
}