package com.ruri

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Arms the alarms stored by [Alarms] with the strongest mechanism Android currently allows.
 *
 * Order of attempts: an exact alarm clock that the system itself shows in the status bar
 * (`setAlarmClock`), then a lower-profile exact wake-up (`setExactAndAllowWhileIdle`), and only
 * then a durable WorkManager job. Nothing here may crash because a permission is missing: a
 * refused exact alarm is recorded in L0 with `"exact":false` and the alarm keeps its inexact
 * plan, so the Commander is still reminded and the difference stays visible in the journal.
 */
object AlarmScheduler {
    const val ACTION_FIRE = "com.ruri.action.ALARM_FIRE"
    private const val WORK_PREFIX = "ru-r1-alarm-"
    private const val SHOW_REQUEST_CODE = 4711

    /** What actually happened when one alarm was armed. */
    data class ScheduleResult(val scheduled: Boolean, val exact: Boolean, val via: String)

    /**
     * The application context of the living process.
     *
     * A tool call runs with the data root but without a Context, so an alarm she creates mid
     * conversation can only be armed through the context remembered here. It is refreshed from
     * the Activity, the foreground service and the background worker; when no context is known
     * yet, the alarm stays durably stored and is armed on the next app start.
     */
    @Volatile private var appContext: Context? = null

    /**
     * The visible Activity, held weakly so the scheduler can never keep a destroyed screen alive.
     *
     * A tool call runs without a Context, so the only way to know whether a foreground window may
     * be opened is to be told by the Activity itself: [attach] when it resumes, [detachActivity]
     * when it pauses.
     */
    @Volatile private var foregroundActivity: java.lang.ref.WeakReference<android.app.Activity>? = null

    fun attach(context: Context) {
        appContext = context.applicationContext
        if (context is android.app.Activity) {
            foregroundActivity = java.lang.ref.WeakReference(context)
        }
    }

    /** Called from the Activity's onPause: there is no visible screen any more. */
    fun detachActivity() {
        foregroundActivity = null
    }

    /** True only for a live, non-finishing, non-destroyed foreground Activity. */
    internal fun hasForegroundActivity(): Boolean {
        val activity = foregroundActivity?.get() ?: return false
        return !activity.isFinishing && !activity.isDestroyed
    }

    /** True when Android will accept an exact alarm from this app. */
    fun canScheduleExact(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                (context.getSystemService(Context.ALARM_SERVICE) as AlarmManager).canScheduleExactAlarms()
            }.getOrDefault(false)
        } else {
            true
        }

    /** Stable request code for an alarm id: the same id must always own the same PendingIntent. */
    internal fun requestCode(id: String): Int = id.hashCode() and 0x7fffffff

    /**
     * Remembers the process context and restores stored alarms.
     *
     * Without the exact-alarm permission this deliberately changes nothing: no alarm is
     * rewritten and no promise is made. The stored plans stay intact and are armed as soon as
     * Android allows it again, or through the inexact fallback.
     */
    fun initialize(context: Context) {
        attach(context)
        val app = appContext ?: return
        if (!canScheduleExact(app)) return
        runCatching { rescheduleAll(app) }
            .onFailure { Log.w("Ruri", "Could not restore stored alarms", it) }
    }

    /**
     * Registers the alarm in the phone's clock app, so it appears in the list the Commander sees.
     *
     * @param visibleAllowed true only for an explicit request in this turn: the visible path brings
     *   the clock app to the foreground, which must never happen on her own initiative.
     */
    fun registerInSystemClock(
        root: File,
        alarm: Alarms.Alarm,
        atMs: Long,
        visibleAllowed: Boolean,
        now: Long = System.currentTimeMillis()
    ): SystemClock.Result {
        val context = appContext
            ?: return SystemClock.Result(false, false, "нет контекста приложения")
        val daily = alarm.kind == Alarms.KIND_DAILY
        // A visible Activity may start the clock app; a background context may not. The weak
        // reference is the only signal that a screen is actually in front of the Commander.
        val foreground = hasForegroundActivity()
        val result = SystemClock.register(
            context, alarm.label, atMs, daily,
            visibleAllowed = visibleAllowed && foreground
        )
        SystemClock.log(root, alarm, atMs, result, now)
        return result
    }

    /** Arms one alarm; [context] may be any context, its application context is used. */
    fun schedule(
        context: Context,
        alarm: Alarms.Alarm,
        now: Long = System.currentTimeMillis()
    ): ScheduleResult = arm(context.applicationContext, alarm, now)

    /**
     * Arms an alarm created by a tool call, which only has the data root.
     *
     * Without a remembered context the record is journaled as not scheduled instead of guessing:
     * an alarm that silently missed its moment would be worse than one that is clearly pending.
     */
    fun scheduleAttached(
        root: File,
        alarm: Alarms.Alarm,
        now: Long = System.currentTimeMillis()
    ): ScheduleResult {
        val context = appContext
        if (context == null) {
            val deferred = ScheduleResult(false, false, "no_context")
            logSchedule(root, alarm, deferred, now, 0L)
            return deferred
        }
        return arm(context, alarm, now, root)
    }

    /** Releases the system-side plan of one alarm id. */
    fun cancel(context: Context, id: String) {
        if (id.isBlank()) return
        runCatching {
            val intent = Intent(context, AlarmReceiver::class.java).apply { action = ACTION_FIRE }
            PendingIntent.getBroadcast(
                context,
                requestCode(id),
                intent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
            )?.cancel()
        }.onFailure { Log.w("Ruri", "Could not cancel the pending alarm intent", it) }
        runCatching { WorkManager.getInstance(context.applicationContext).cancelUniqueWork(workName(id)) }
            .onFailure { Log.w("Ruri", "Could not cancel the fallback alarm work", it) }
    }

    /** Cancels an alarm id whose Context is only known through [initialize]/[attach]. */
    fun cancelAttached(id: String) {
        val context = appContext ?: return
        cancel(context, id)
    }

    /**
     * Re-arms every stored alarm after a reboot or a fresh process start.
     *
     * A moment that passed while the phone was off is not replayed as a fresh alarm: it is
     * journaled as `boot_alarm_skipped`, a one-shot alarm is closed there, and a daily reminder
     * moves on to its next occurrence.
     */
    fun rescheduleAll(context: Context) {
        val app = context.applicationContext
        attach(app)
        val root = app.filesDir
        FileManager.init(root)
        val now = System.currentTimeMillis()
        Alarms.active(root).forEach { alarm ->
            val missed = Alarms.missedOccurrence(alarm, now)
            if (missed == null) {
                schedule(app, alarm, now)
            } else {
                Alarms.recordBootSkip(root, alarm, now, now - missed)
                if (alarm.kind == Alarms.KIND_ONCE) {
                    // Ringing hours late would be a false alarm: the moment is gone for good.
                    Alarms.complete(root, alarm.id, now)
                } else {
                    schedule(app, alarm, now)
                }
            }
        }
    }

    private fun arm(
        context: Context,
        alarm: Alarms.Alarm,
        now: Long,
        root: File = context.filesDir
    ): ScheduleResult {
        val moment = Alarms.nextTriggerMs(alarm, now)
        val whenMs = if (moment > 0L) moment.coerceAtLeast(now) else now + 60_000L
        val manager = runCatching {
            context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        }.getOrNull()
        val operation = fireIntent(context, alarm)
        var result: ScheduleResult? = null
        if (manager != null && canScheduleExact(context)) {
            result = alarmClock(manager, whenMs, operation, context)
            if (result == null) result = exactAndAllowWhileIdle(manager, whenMs, operation)
        } else if (manager != null) {
            // On Android 12+ a forbidden exact alarm answers with SecurityException; the attempt
            // itself is still made so the fallback is chosen by the platform, not by a guess.
            result = exactAndAllowWhileIdle(manager, whenMs, operation)
        }
        val outcome = result ?: workManagerFallback(context, alarm, whenMs - now)
        logSchedule(root, alarm, outcome, now, whenMs)
        return outcome
    }

    private fun alarmClock(
        manager: AlarmManager,
        whenMs: Long,
        operation: PendingIntent,
        context: Context
    ): ScheduleResult? = try {
        val show = PendingIntent.getActivity(
            context,
            SHOW_REQUEST_CODE,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        manager.setAlarmClock(AlarmManager.AlarmClockInfo(whenMs, show), operation)
        ScheduleResult(true, true, "alarm_clock")
    } catch (e: Exception) {
        Log.w("Ruri", "Alarm clock refused; trying a plain exact alarm", e)
        null
    }

    private fun exactAndAllowWhileIdle(
        manager: AlarmManager,
        whenMs: Long,
        operation: PendingIntent
    ): ScheduleResult? = try {
        manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, whenMs, operation)
        ScheduleResult(true, true, "exact_allow_while_idle")
    } catch (e: Exception) {
        Log.w("Ruri", "Exact alarm refused; falling back to scheduled work", e)
        null
    }

    private fun workManagerFallback(context: Context, alarm: Alarms.Alarm, delayMs: Long): ScheduleResult = try {
        val request = OneTimeWorkRequestBuilder<AlarmFallbackWorker>()
            .setInitialDelay(delayMs.coerceAtLeast(1_000L), TimeUnit.MILLISECONDS)
            .setInputData(Data.Builder().putString(AlarmReceiver.EXTRA_ALARM_ID, alarm.id).build())
            .addTag(workName(alarm.id))
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork(workName(alarm.id), ExistingWorkPolicy.REPLACE, request)
        ScheduleResult(true, false, "workmanager")
    } catch (e: Exception) {
        Log.e("Ruri", "No alarm mechanism accepted the alarm", e)
        ScheduleResult(false, false, "none")
    }

    private fun fireIntent(context: Context, alarm: Alarms.Alarm): PendingIntent {
        val intent = Intent(context, AlarmReceiver::class.java).apply {
            action = ACTION_FIRE
            putExtra(AlarmReceiver.EXTRA_ALARM_ID, alarm.id)
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode(alarm.id),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun workName(id: String): String = WORK_PREFIX + id

    private fun logSchedule(
        root: File,
        alarm: Alarms.Alarm,
        result: ScheduleResult,
        now: Long,
        whenMs: Long
    ) {
        runCatching {
            FileManager.appendEvent(root, JSONObject()
                .put("type", "alarm_set")
                .put("ts", now)
                .put("source", "alarms")
                .put("alarm_id", alarm.id)
                .put("kind", alarm.kind)
                .put("label", alarm.label)
                .put("at", if (alarm.kind == Alarms.KIND_DAILY) alarm.time else alarm.at)
                .put("trigger_at", whenMs)
                .put("exact", result.exact)
                .put("via", result.via)
                .put("scheduled", result.scheduled))
        }.onFailure { Log.w("Ruri", "Could not journal the alarm schedule", it) }
    }
}

/**
 * Last-resort delivery for an alarm Android would not accept as an exact one.
 *
 * WorkManager is inexact, so the moment can slip later; it never runs earlier, and a job that
 * somehow woke too early re-arms itself instead of dropping the alarm.
 */
class AlarmFallbackWorker(context: Context, parameters: WorkerParameters) : Worker(context, parameters) {
    override fun doWork(): Result {
        val id = inputData.getString(AlarmReceiver.EXTRA_ALARM_ID) ?: return Result.failure()
        return try {
            if (!AlarmReceiver.deliver(applicationContext, id)) {
                val root = applicationContext.filesDir
                val alarm = Alarms.find(root, id)
                if (alarm != null && alarm.state == Alarms.STATE_ACTIVE &&
                    !Alarms.isDue(alarm, System.currentTimeMillis())
                ) {
                    AlarmScheduler.schedule(applicationContext, alarm)
                }
            }
            Result.success()
        } catch (e: Exception) {
            // One delivered alarm must never turn into an endless retry loop.
            Log.e("Ruri", "Alarm fallback delivery failed", e)
            Result.failure()
        }
    }
}
