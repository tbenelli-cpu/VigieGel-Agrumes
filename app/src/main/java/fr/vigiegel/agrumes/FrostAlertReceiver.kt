package fr.vigiegel.agrumes

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.Executors
import kotlin.math.roundToInt

class FrostAlertReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val prefs = context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE)
        val notifEnabled = prefs.getBoolean("notif_enabled", false)
        val notifHour = prefs.getInt("notif_hour", 18)
        val notifMin = prefs.getInt("notif_min", 0)
        val alertThreshold = ((prefs.getFloat("alert_threshold", 2.0f).toDouble() * 10.0).roundToInt() / 10.0)
        val lang = prefs.getString("lang", "fr") ?: "fr"
        val windNotifEnabled = prefs.getBoolean("wind_notif_enabled", false)
        val windAlertThreshold = prefs.getInt("wind_alert_threshold", 60)

        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) {
            scheduleDailyCheck(context, notifEnabled, notifHour, notifMin)
            return
        }

        val isTest = intent?.getBooleanExtra("is_test", false) ?: false
        if (!isTest) {
            scheduleDailyCheck(context, notifEnabled, notifHour, notifMin)
        }

        val pendingResult = goAsync()
        Executors.newSingleThreadExecutor().execute {
            try {
                val lat = prefs.getFloat("lat", 48.6644f).toDouble()
                val lon = prefs.getFloat("lon", 2.3514f).toDouble()
                val city = prefs.getString("city", "Mon jardin") ?: "Mon jardin"
                val offset = ((prefs.getFloat("offset", 0.0f).toDouble() * 10.0).roundToInt() / 10.0)

                val apiUrl = String.format(
                    Locale.US,
                    "https://api.open-meteo.com/v1/meteofrance?latitude=%.4f&longitude=%.4f" +
                            "&hourly=temperature_2m,wind_speed_10m,wind_gusts_10m,cloud_cover&timezone=auto&forecast_days=2",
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
                val gusts = hourly.getJSONArray("wind_gusts_10m")
                val clouds = hourly.getJSONArray("cloud_cover")

                val cal = Calendar.getInstance()
                val sdfDate = SimpleDateFormat("yyyy-MM-dd", Locale.US)
                val todayStr = sdfDate.format(cal.time)
                cal.add(Calendar.DAY_OF_YEAR, 1)
                val tomorrowStr = sdfDate.format(cal.time)

                var minRawAbri = Double.MAX_VALUE
                var minAbri = Double.MAX_VALUE
                var minPot = Double.MAX_VALUE
                var minHour = "--h--"

                var maxGustTomorrow = 0.0
                var maxWindTomorrow = 0.0
                var maxGustHourTomorrow = "--h--"

                for (i in 0 until times.length()) {
                    val tStr = times.getString(i)
                    val hourNum = tStr.substringAfter("T").substringBefore(":").toIntOrNull() ?: 0
                    val nowHour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
                    val isTonight = if (nowHour < 9) {
                        tStr.startsWith(todayStr) && hourNum in nowHour..10
                    } else {
                        (tStr.startsWith(todayStr) && hourNum >= 18) ||
                                (tStr.startsWith(tomorrowStr) && hourNum <= 10)
                    }

                    val windVal = if (!winds.isNull(i)) winds.getDouble(i) else 0.0
                    val gustVal = if (!gusts.isNull(i)) gusts.getDouble(i) else windVal
                    val windTargetDate = if (nowHour < 9) todayStr else tomorrowStr; if (tStr.startsWith(windTargetDate) && (nowHour >= 9 || hourNum >= nowHour)) {
                        if (windVal > maxWindTomorrow) maxWindTomorrow = windVal
                        if (gustVal > maxGustTomorrow) {
                            maxGustTomorrow = gustVal
                            maxGustHourTomorrow = tStr.substringAfter("T")
                        }
                    }

                    if (isTonight && !temps.isNull(i)) {
                        val raw2m = temps.getDouble(i)
                        val t2m = raw2m + offset
                        val wind = if (!winds.isNull(i)) winds.getDouble(i) else 10.0
                        val cloud = if (!clouds.isNull(i)) clouds.getDouble(i) else 50.0
                        val clearSky = (100.0 - cloud) / 100.0
                        val calmWind = if (wind < 8.0) (8.0 - wind) / 8.0 else 0.2
                        val potTemp = t2m - (0.6 + 1.6 * clearSky * calmWind)

                        if (raw2m < minRawAbri) minRawAbri = raw2m
                        if (t2m < minAbri) {
                            minAbri = t2m
                            minHour = tStr.substringAfter("T")
                        }
                        if (potTemp < minPot) minPot = potTemp
                    }
                }

                if (minAbri != Double.MAX_VALUE) {
                    val snapTime = if (notifEnabled) {
                        String.format(Locale.US, "%02d:%02d", notifHour, notifMin)
                    } else {
                        "19:00"
                    }
                    saveForecastSnapshot(context, tomorrowStr, city, snapTime, minRawAbri, minAbri, minPot)
                    FrostWidgetProvider.triggerUpdate(context)

                    if ((notifEnabled && minPot <= alertThreshold) || isTest) {
                        sendNotification(context, lang, city, minAbri, minPot, minHour, offset, isTest, alertThreshold)
                    }
                }

                if ((windNotifEnabled && maxGustTomorrow >= windAlertThreshold) || (isTest && windNotifEnabled)) {
                    sendWindNotification(
                        context, lang, city,
                        maxGustTomorrow.roundToInt(),
                        maxWindTomorrow.roundToInt(),
                        maxGustHourTomorrow,
                        windAlertThreshold,
                        isTest
                    )
                }
            } catch (_: Exception) {
                val city = prefs.getString("city", "Mon jardin") ?: "Mon jardin"
                val offset = ((prefs.getFloat("offset", 0.0f).toDouble() * 10.0).roundToInt() / 10.0)
                if (prefs.contains("snap_pot") && prefs.contains("snap_cal")) {
                    val cachedPot = prefs.getFloat("snap_pot", 10.0f).toDouble()
                    val cachedCal = prefs.getFloat("snap_cal", 10.0f).toDouble()
                    if ((notifEnabled && cachedPot <= alertThreshold) || isTest) {
                        sendNotification(context, lang, city, cachedCal, cachedPot, "--h--", offset, isTest, alertThreshold)
                    }
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        private const val CHANNEL_ID = "vigiegel_alert_channel"
        private const val WIND_CHANNEL_ID = "vigiegel_wind_channel"

        fun saveForecastSnapshot(
            context: Context,
            targetNightDate: String,
            city: String,
            timeTag: String,
            rawMin: Double,
            calMin: Double,
            potMin: Double
        ) {
            context.getSharedPreferences(MainActivity.PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString("snap_target_date", targetNightDate)
                .putString("snap_city", city)
                .putString("snap_time", timeTag)
                .putFloat("snap_raw", rawMin.toFloat())
                .putFloat("snap_cal", calMin.toFloat())
                .putFloat("snap_pot", potMin.toFloat())
                .apply()
        }

        fun scheduleDailyCheck(context: Context, enabled: Boolean, hourOfDay: Int = 18, minute: Int = 0) {
            val am = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val intent = Intent(context, FrostAlertReceiver::class.java).apply {
                action = "fr.vigiegel.agrumes.ACTION_CHECK_FROST"
            }
            val pi = PendingIntent.getBroadcast(
                context, 2001, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            am.cancel(pi)

            val targetHour = if (enabled) hourOfDay else 19
            val targetMinute = if (enabled) minute else 0

            val cal = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, targetHour)
                set(Calendar.MINUTE, targetMinute)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
                if (timeInMillis <= System.currentTimeMillis()) {
                    add(Calendar.DAY_OF_YEAR, 1)
                }
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, cal.timeInMillis, pi)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    val showIntent = Intent(context, MainActivity::class.java)
                    val showPi = PendingIntent.getActivity(
                        context, 2002, showIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                    val alarmInfo = AlarmManager.AlarmClockInfo(cal.timeInMillis, showPi)
                    am.setAlarmClock(alarmInfo, pi)
                } else {
                    am.setExact(AlarmManager.RTC_WAKEUP, cal.timeInMillis, pi)
                }
            } catch (_: SecurityException) {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, cal.timeInMillis, pi)
            }
        }

        fun sendNotification(
            context: Context,
            lang: String,
            city: String,
            minAbri: Double,
            minPot: Double,
            minHour: String,
            offset: Double,
            isTest: Boolean,
            alertThreshold: Double = 2.0
        ) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    StringsProvider.t(lang, "notif_channel_name"),
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = StringsProvider.t(lang, "notif_channel_desc")
                }
                nm.createNotificationChannel(channel)
            }

            val openIntent = Intent(context, MainActivity::class.java)
            val contentPi = PendingIntent.getActivity(
                context, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val title = when {
                minPot <= -2.5 -> StringsProvider.t(lang, "notif_sev", city)
                minPot <= 0.0 -> StringsProvider.t(lang, "notif_mod", city)
                minPot <= alertThreshold -> StringsProvider.t(lang, "notif_watch", city)
                else -> StringsProvider.t(lang, "notif_test_ok", city)
            }

            val offsetTxt = if (offset != 0.0) StringsProvider.t(lang, "notif_offset_tag", offset) else ""
            val body = StringsProvider.t(lang, "notif_body", minAbri, minHour, minPot, offsetTxt)

            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(context, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(context)
            }

            builder.setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setCategory(Notification.CATEGORY_ALARM)
                .setContentIntent(contentPi)
                .setAutoCancel(true)

            nm.notify(if (isTest) 3002 else 3001, builder.build())
        }

        fun sendWindNotification(
            context: Context,
            lang: String,
            city: String,
            maxGust: Int,
            maxWind: Int,
            maxHour: String,
            threshold: Int,
            isTest: Boolean
        ) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    WIND_CHANNEL_ID,
                    StringsProvider.t(lang, "wind_notif_channel_name"),
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = StringsProvider.t(lang, "wind_notif_channel_desc")
                }
                nm.createNotificationChannel(channel)
            }

            val openIntent = Intent(context, MainActivity::class.java)
            val contentPi = PendingIntent.getActivity(
                context, 1, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val title = if (maxGust >= threshold) {
                StringsProvider.t(lang, "wind_notif_title", city)
            } else {
                StringsProvider.t(lang, "wind_notif_test_ok", city)
            }
            val bodyKey = if (Calendar.getInstance().get(Calendar.HOUR_OF_DAY) < 9) "wind_notif_body_today" else "wind_notif_body"; val body = StringsProvider.t(lang, bodyKey, maxGust, maxHour, maxWind)

            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(context, WIND_CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(context)
            }

            builder.setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setCategory(Notification.CATEGORY_ALARM)
                .setContentIntent(contentPi)
                .setAutoCancel(true)

            nm.notify(if (isTest) 3004 else 3003, builder.build())
        }
    }
}