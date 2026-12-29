package com.example.jarvis

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject

data class JarvisReminder(
    val id: Int,
    val title: String,
    val triggerAtMillis: Long
)

/** Lightweight local reminder store backed by AlarmManager and app-private preferences. */
class JarvisTaskScheduler(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("jarvis_planner", Context.MODE_PRIVATE)
    private val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    @Synchronized
    fun schedule(title: String, triggerAtMillis: Long): JarvisReminder {
        require(title.isNotBlank()) { "Название напоминания пустое." }
        require(triggerAtMillis > System.currentTimeMillis()) { "Время напоминания должно быть в будущем." }
        val id = prefs.getInt(KEY_NEXT_ID, 1)
        prefs.edit().putInt(KEY_NEXT_ID, id + 1).apply()
        val reminder = JarvisReminder(id, title.trim(), triggerAtMillis)
        val all = reminders().toMutableList().apply { add(reminder) }
        save(all)
        scheduleAlarm(reminder)
        return reminder
    }

    @Synchronized
    fun reminders(): List<JarvisReminder> {
        val raw = prefs.getString(KEY_ITEMS, "[]") ?: "[]"
        val array = try { JSONArray(raw) } catch (_: Exception) { JSONArray() }
        return buildList {
            for (i in 0 until array.length()) {
                val item = array.optJSONObject(i) ?: continue
                val id = item.optInt("id", -1)
                val title = item.optString("title")
                val time = item.optLong("time", 0L)
                if (id > 0 && title.isNotBlank() && time > 0L) {
                    add(JarvisReminder(id, title, time))
                }
            }
        }.sortedBy { it.triggerAtMillis }
    }

    @Synchronized
    fun cancel(id: Int): Boolean {
        val current = reminders()
        if (current.none { it.id == id }) return false
        alarmManager.cancel(pendingIntent(id))
        save(current.filterNot { it.id == id })
        return true
    }

    @Synchronized
    fun removeDelivered(id: Int) {
        save(reminders().filterNot { it.id == id })
    }

    @Synchronized
    fun rescheduleAll() {
        reminders().filter { it.triggerAtMillis > System.currentTimeMillis() }.forEach(::scheduleAlarm)
    }

    private fun scheduleAlarm(reminder: JarvisReminder) {
        val pi = pendingIntent(reminder.id)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && alarmManager.canScheduleExactAlarms()) {
            alarmManager.setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                reminder.triggerAtMillis,
                pi
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                reminder.triggerAtMillis,
                pi
            )
        } else {
            @Suppress("DEPRECATION")
            alarmManager.set(AlarmManager.RTC_WAKEUP, reminder.triggerAtMillis, pi)
        }
    }

    private fun pendingIntent(id: Int): PendingIntent {
        val intent = Intent(appContext, JarvisReminderReceiver::class.java)
            .setAction(JarvisReminderReceiver.ACTION_REMIND)
            .putExtra(JarvisReminderReceiver.EXTRA_ID, id)
        return PendingIntent.getBroadcast(
            appContext,
            id,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun save(items: List<JarvisReminder>) {
        val array = JSONArray()
        items.forEach { reminder ->
            array.put(JSONObject()
                .put("id", reminder.id)
                .put("title", reminder.title)
                .put("time", reminder.triggerAtMillis))
        }
        prefs.edit().putString(KEY_ITEMS, array.toString()).apply()
    }

    companion object {
        private const val KEY_ITEMS = "reminders"
        private const val KEY_NEXT_ID = "next_id"
    }
}
