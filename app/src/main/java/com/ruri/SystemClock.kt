package com.ruri

import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.AlarmClock
import org.json.JSONObject
import java.io.File
import java.util.Calendar

/**
 * Registers her alarms in the phone's own clock app.
 *
 * The internal scheduler already wakes her on time, but that alarm lives only inside Ruri: it shows
 * as a notification and never appears in the list of alarms the Commander sees when he opens
 * «Часы». His request was explicit — the alarm should be a real one, in the system app.
 *
 * Two mechanisms exist, and the choice is not cosmetic:
 *
 *  - `ACTION_SET_ALARM` with `EXTRA_SKIP_UI` is silent, but since Android 10 a background app may
 *    not start another app's activity at all, so most devices refuse it.
 *  - `ACTION_SET_ALARM` without the flag opens the clock app with everything pre-filled. It always
 *    works, at the cost of a visible window.
 *
 * So the silent attempt goes first, and if the platform refuses it we fall back to the visible one.
 * That window is only ever opened by an explicit request from the Commander: calling this during
 * autonomous thinking would throw a clock app in his face without him asking.
 */
object SystemClock {

    /** True when the request reached the clock app. */
    data class Result(val ok: Boolean, val silent: Boolean, val detail: String)

    /**
     * Writes the alarm into the system clock app.
     *
     * @param atMs epoch milliseconds the alarm should ring at.
     * @param visibleAllowed true only when the Commander asked for the alarm in this turn, because
     *   the visible path brings the clock app to the foreground.
     */
    fun register(
        context: Context,
        label: String,
        atMs: Long,
        daily: Boolean,
        visibleAllowed: Boolean
    ): Result {
        if (atMs <= 0L) return Result(false, false, "время не задано")
        val calendar = Calendar.getInstance().apply { timeInMillis = atMs }
        val hour = calendar.get(Calendar.HOUR_OF_DAY)
        val minute = calendar.get(Calendar.MINUTE)
        val safeLabel = label.trim().take(80).ifBlank { "Рури" }

        val silent = attempt(context, safeLabel, hour, minute, daily, skipUi = true)
        if (silent.ok) return silent
        if (!visibleAllowed) {
            return Result(false, false, "системные Часы не приняли запрос без окна: ${silent.detail}")
        }
        val visible = attempt(context, safeLabel, hour, minute, daily, skipUi = false)
        return if (visible.ok) visible else Result(false, false, visible.detail)
    }

    private fun attempt(
        context: Context,
        label: String,
        hour: Int,
        minute: Int,
        daily: Boolean,
        skipUi: Boolean
    ): Result {
        val intent = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, hour)
            putExtra(AlarmClock.EXTRA_MINUTES, minute)
            putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, skipUi)
            // The two clock apps in the wild read different keys for the same idea, so both are
            // written: an unknown extra is ignored, a missing one silently becomes a one-shot.
            putExtra("android.intent.extra.alarm.DAYS", intArrayOf())
            if (daily) {
                putExtra(AlarmClock.EXTRA_DAYS, (1..7).toList().toIntArray())
                putExtra("android.intent.extra.alarm.DAYS", (1..7).toList().toIntArray())
            }
            if (skipUi && Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            } else {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }
        return runCatching {
            if (intent.resolveActivity(context.packageManager) == null) {
                return Result(false, skipUi, "на телефоне нет приложения Часы")
            }
            context.startActivity(intent)
            Result(true, skipUi, if (skipUi) "добавлен тихо" else "добавлен через окно Часов")
        }.getOrElse { error ->
            // A SecurityException or ActivityNotFound here is the normal answer of a background
            // app on Android 10+, not a defect: the caller falls back to the visible window.
            Result(false, skipUi, error.javaClass.simpleName + ": " + (error.message ?: "отказ"))
        }
    }

    /** Journaled so the outcome is visible instead of guessed. */
    fun log(root: File, alarm: Alarms.Alarm, atMs: Long, result: Result, now: Long) {
        runCatching {
            FileManager.appendEvent(root, JSONObject()
                .put("type", "alarm_system_clock")
                .put("alarm_id", alarm.id)
                .put("at", atMs)
                .put("ok", result.ok)
                .put("silent", result.silent)
                .put("detail", result.detail.take(160))
                .put("ts", now))
        }
    }
}
