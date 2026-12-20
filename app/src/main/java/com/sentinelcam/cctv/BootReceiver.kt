package com.sentinelcam.cctv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            val prefs = context.getSharedPreferences("sentinel_prefs", Context.MODE_PRIVATE)
            val autoBoot = prefs.getBoolean("auto_boot", true)
            val hasConfig = !prefs.getString("sb_url", "").isNullOrEmpty()
            if (autoBoot && hasConfig) {
                val serviceIntent = Intent(context, CctvForegroundService::class.java)
                ContextCompat.startForegroundService(context, serviceIntent)
            }
        }
    }
}