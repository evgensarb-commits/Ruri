package com.ruri

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationManagerCompat
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.OffsetDateTime
import java.util.UUID

object AlarmScheduler {
    private const val PATH = "memory/alarms.json"
    private const val CHANNEL_ID = "ruri_alarms"
    private const val ACTION_PREFIX = "com.ruri.ALARM."
    private val lock = Any()
    @Volatile private var appContext: Context? = null

    data class ScheduleResult(
        val success: Boolean,
        val id: String = "",
        val exact: Boolean = false,
        val message: String
    )

    fun initialize(context: Context) {
        appContext = context.applicationContext
        AlarmReceiver.ensureChannel(context.applicationContext)
    }

    internal fun parseTriggerAt(value: String): Long? =
        runCatching { OffsetDateTime.parse(value.trim()).toInstant().toEpochMilli() }.getOrNull()

    fun exactAlarmAccessGranted(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

    /** App-level and alarm-channel notification switches must both permit delivery. */
    fun notificationsEnabled(context: Context): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = context.getSystemService(NotificationManager::class.java)
                .getNotificationChannel(CHANNEL_ID)
            if (channel != null && channel.importance == NotificationManager.IMPORTANCE_NONE) return false
        }
        return true
    }

    fun schedule(root: File, triggerAt: Long, label: String): ScheduleResult {
        val context = appContext
            ?: return ScheduleResult(false, message = "Служба будильников ещё не инициализирована")
        if (triggerAt <= System.currentTimeMillis() + 5_000L) {
            return ScheduleResult(false, message = "Время будильника должно быть в будущем")
        }
        if (!notificationsEnabled(context)) {
            return ScheduleResult(
                false,
                message = "Android заблокировал уведомления Рури. Разреши уведомления приложения в настройках Android, затем попроси поставить будильник ещё раз."
            )
        }
        val safeLabel = SecretRedactor.redactText(label.trim()).take(160)
        if (safeLabel.isBlank()) return ScheduleResult(false, message = "Нужно указать, о чём напомнить")
        val id = UUID.randomUUID().toString()
        val exact = exactAlarmAccessGranted(context)
        synchronized(lock) {
            val state = readState(root)
            val alarms = state.optJSONArray("alarms") ?: JSONArray()
            alarms.put(JSONObject()
                .put("id", id)
                .put("at", triggerAt)
                .put("label", safeLabel)
                .put("created_at", System.currentTimeMillis())
                .put("exact", exact))
            state.put("alarms", alarms).put("updated_at", System.currentTimeMillis())
            FileManager.write(root, PATH, state.toString(2))
        }
        return try {
            schedulePendingIntent(context, id, triggerAt, safeLabel, exact)
            ScheduleResult(
                success = true,
                id = id,
                exact = exact,
                message = if (exact) "Точный будильник установлен." else
                    "Будильник установлен в приблизительном режиме: Android не разрешил точные сигналы. Включи разрешение «Точные будильники» в настройках Рури."
            )
        } catch (error: Exception) {
            remove(root, id)
            ScheduleResult(false, id = id, message = "Android не смог установить будильник: ${error.message ?: "ошибка"}")
        }
    }

    fun restore(context: Context) {
        initialize(context)
        val root = context.applicationContext.filesDir
        val alarms = synchronized(lock) { readState(root).optJSONArray("alarms") ?: JSONArray() }
        val now = System.currentTimeMillis()
        for (index in 0 until alarms.length()) {
            val item = alarms.optJSONObject(index) ?: continue
            val id = item.optString("id")
            val at = item.optLong("at", 0L)
            val label = item.optString("label")
            if (id.isBlank() || label.isBlank()) continue
            if (at <= now) {
                remove(root, id)
                continue
            }
            val exact = exactAlarmAccessGranted(context.applicationContext)
            runCatching { schedulePendingIntent(context.applicationContext, id, at, label, exact) }
        }
    }

    internal fun remove(root: File, id: String) {
        synchronized(lock) {
            val state = readState(root)
            val old = state.optJSONArray("alarms") ?: JSONArray()
            val kept = JSONArray()
            for (index in 0 until old.length()) {
                val alarm = old.optJSONObject(index) ?: continue
                if (alarm.optString("id") != id) kept.put(alarm)
            }
            state.put("alarms", kept).put("updated_at", System.currentTimeMillis())
            FileManager.write(root, PATH, state.toString(2))
        }
    }

    private fun readState(root: File): JSONObject {
        val raw = FileManager.read(root, PATH)
        return if (raw.isBlank()) JSONObject().put("alarms", JSONArray())
        else runCatching { JSONObject(raw) }.getOrElse { JSONObject().put("alarms", JSONArray()) }
    }

    private fun schedulePendingIntent(
        context: Context,
        id: String,
        at: Long,
        label: String,
        exact: Boolean
    ) {
        val manager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val requestCode = id.hashCode() and 0x7fffffff
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
        val fireIntent = Intent(context, AlarmReceiver::class.java)
            .setAction(ACTION_PREFIX + id)
            .putExtra(AlarmReceiver.EXTRA_ID, id)
            .putExtra(AlarmReceiver.EXTRA_LABEL, label)
        val firePending = PendingIntent.getBroadcast(context, requestCode, fireIntent, flags)

        if (exact) {
            val showIntent = Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            val showPending = PendingIntent.getActivity(context, requestCode + 1, showIntent, flags)
            manager.setAlarmClock(AlarmManager.AlarmClockInfo(at, showPending), firePending)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, firePending)
        } else {
            manager.set(AlarmManager.RTC_WAKEUP, at, firePending)
        }
    }
}
