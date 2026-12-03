package com.ruri

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Fires a stored alarm: the Commander is notified, the moment reaches her journal, and a daily
 * reminder is re-armed for its next occurrence.
 *
 * The receiver is intentionally thin. Everything it needs is in [Alarms] (the record, the L0
 * entries) and [AlarmScheduler] (the next plan), so the same delivery path serves both the
 * Android alarm clock and the WorkManager fallback, and it can be tested without Android.
 */
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != AlarmScheduler.ACTION_FIRE) return
        val id = intent.getStringExtra(EXTRA_ALARM_ID).orEmpty()
        if (id.isBlank()) return
        try {
            deliver(context.applicationContext, id)
        } catch (e: Exception) {
            Log.e("Ruri", "Alarm delivery failed", e)
        }
    }

    companion object {
        const val EXTRA_ALARM_ID = "alarm_id"

        /**
         * Rings one alarm by id. Returns false when the id is unknown, already closed, or its
         * moment has not arrived — in those cases the caller has nothing to report either.
         */
        fun deliver(context: Context, id: String): Boolean {
            val root = context.filesDir
            FileManager.init(root)
            val stored = Alarms.find(root, id) ?: return false
            if (stored.state != Alarms.STATE_ACTIVE) return false
            val now = System.currentTimeMillis()
            if (!Alarms.isDue(stored, now)) return false
            val fired = Alarms.fire(root, stored, now) ?: return false
            ring(context, fired)
            if (fired.kind == Alarms.KIND_DAILY) AlarmScheduler.schedule(context, fired, now)
            return true
        }

        private fun ring(context: Context, alarm: Alarms.Alarm) {
            val text = alarm.label.ifBlank { "Будильник" }
            Notifier.alarm(context, text, AlarmScheduler.requestCode(alarm.id))
        }
    }
}
