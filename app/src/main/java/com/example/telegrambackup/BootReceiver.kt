package com.example.telegrambackup

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            val prefs = PrefsManager(context)
            // The service also keeps new files locally while offline or unlicensed.
            if (prefs.isRunning) {
                val serviceIntent = Intent(context, BackupForegroundService::class.java)
                ContextCompat.startForegroundService(context, serviceIntent)
                ServiceWatchdogWorker.schedule(context)
            }
        }
    }
}
