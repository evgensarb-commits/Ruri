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

    /** Where a pending system-clock request waits for the app to come to the foreground. */
    private const val PENDING_PATH = "memory/clock_pending.json"

    /** Older than this and the moment has passed: writing the alarm would be pointless. */
    private const val PENDING_TTL_MS = 6L * 60L * 60L * 1000L

    /**
     * Outcome of a registration attempt.
     *
     * `deferred` is its own case and not a failure: from Android 10 a background app simply may not
     * start another app's screen, so the honest answer is "not yet, open the app and I will".
     */
    data class Result(
        val ok: Boolean,
        val silent: Boolean,
        val detail: String,
        val deferred: Boolean = false
    )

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
        if (visibleAllowed) {
            val visible = attempt(context, safeLabel, hour, minute, daily, skipUi = false)
            if (visible.ok) return visible
        }
        // Both paths were refused. On Android 10+ that is the expected answer while Ruri is in the
        // background, and it is fixable: the request is stored and replayed when the Commander opens
        // the app, where starting the clock app's screen is allowed again.
        queue(
            context, safeLabel, hour, minute, daily,
            if (daily) 0L else atMs, System.currentTimeMillis()
        )
        return Result(
            false, false,
            "Андроид не дал открыть «Часы», пока приложение в фоне; запрос сохранён и сработает, " +
                "как только ты откроешь Рури",
            deferred = true
        )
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

    /** Stores a request that could not be delivered yet. */
    private fun queue(
        context: Context,
        label: String,
        hour: Int,
        minute: Int,
        daily: Boolean,
        atMs: Long,
        now: Long
    ) {
        runCatching {
            val root = context.applicationContext.filesDir
            val file = JSONObject(FileManager.read(root, PENDING_PATH))
            val list = file.optJSONArray("pending") ?: org.json.JSONArray()
            // One entry per moment: asking twice must not open two identical clock windows.
            for (i in 0 until list.length()) {
                val item = list.optJSONObject(i) ?: continue
                if (item.optInt("hour") == hour && item.optInt("minute") == minute &&
                    item.optBoolean("daily") == daily
                ) {
                    return@runCatching
                }
            }
            list.put(JSONObject()
                .put("label", label.take(80))
                .put("hour", hour)
                .put("minute", minute)
                .put("daily", daily)
                .put("at", atMs)
                .put("created_at", now))
            file.put("pending", list)
            FileManager.write(root, PENDING_PATH, file.toString(2))
            FileManager.appendEvent(root, JSONObject()
                .put("type", "alarm_clock_deferred")
                .put("label", label.take(80))
                .put("hour", hour)
                .put("minute", minute)
                .put("ts", now))
        }
    }

    /**
     * Replays stored requests. Must be called from a visible Activity.
     *
     * @return how many clock-app entries were created now.
     */
    fun flushPending(context: Context, now: Long = System.currentTimeMillis()): Int {
        val root = context.applicationContext.filesDir
        val file = runCatching { JSONObject(FileManager.read(root, PENDING_PATH)) }.getOrNull()
            ?: return 0
        val list = file.optJSONArray("pending") ?: return 0
        if (list.length() == 0) return 0

        val kept = org.json.JSONArray()
        var delivered = 0
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val createdAt = item.optLong("created_at", 0L)
            val daily = item.optBoolean("daily")
            val atMs = item.optLong("at", 0L)
            // A one-shot whose moment has passed is dropped rather than rung late; a daily one has
            // no moment to miss.
            val stale = !daily && (atMs <= 0L || now - atMs > 30L * 60L * 1000L)
            val expired = createdAt > 0L && now - createdAt > PENDING_TTL_MS
            if (stale || expired) {
                runCatching {
                    FileManager.appendEvent(root, JSONObject()
                        .put("type", "alarm_clock_dropped")
                        .put("label", item.optString("label"))
                        .put("reason", if (expired) "истёк срок" else "время прошло")
                        .put("ts", now))
                }
                continue
            }
            val attemptResult = attempt(
                context.applicationContext,
                item.optString("label"),
                item.optInt("hour"),
                item.optInt("minute"),
                daily,
                skipUi = false
            )
            if (attemptResult.ok) {
                delivered++
                runCatching {
                    FileManager.appendEvent(root, JSONObject()
                        .put("type", "alarm_clock_added")
                        .put("label", item.optString("label"))
                        .put("deferred", true)
                        .put("ts", now))
                }
            } else {
                kept.put(item)
            }
        }
        runCatching {
            file.put("pending", kept)
            FileManager.write(root, PENDING_PATH, file.toString(2))
        }
        return delivered
    }

    /** True when something is waiting for the next visit to the app. */
    fun hasPending(context: Context): Boolean = runCatching {
        val root = context.applicationContext.filesDir
        (JSONObject(FileManager.read(root, PENDING_PATH)).optJSONArray("pending")?.length() ?: 0) > 0
    }.getOrDefault(false)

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
