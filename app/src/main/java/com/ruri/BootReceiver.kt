package com.ruri

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        try {
            LifeScheduler.ensurePeriodic(context.applicationContext)
            Thinker.wake(context.applicationContext, "загрузка_телефона")
        } catch (e: Exception) {
            Log.e("Ruri", "Could not restore scheduled life after boot", e)
        }
        try {
            // Android forgets every pending alarm across a reboot; the stored ones are re-armed
            // here. Moments that passed while the phone was off are journaled as skipped.
            AlarmScheduler.rescheduleAll(context.applicationContext)
        } catch (e: Exception) {
            Log.e("Ruri", "Could not restore alarms after boot", e)
        }
        try {
            ContextCompat.startForegroundService(context, Intent(context, RuriService::class.java))
        } catch (e: Exception) {
            // WorkManager remains the durable fallback when Android blocks a boot-time FGS start.
            Log.w("Ruri", "Foreground service start after boot was blocked; scheduled work remains", e)
        }
    }
}