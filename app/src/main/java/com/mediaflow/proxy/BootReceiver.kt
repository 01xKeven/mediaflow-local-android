package com.mediaflow.proxy

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED) return

        // Check autoStart preference before launching service.
        val repo = ConfigRepository(context)
        CoroutineScope(Dispatchers.IO).launch {
            val cfg = repo.config.first()
            if (cfg.autoStart && (BuildConfig.FLAVOR != "mobile" || AdSessionManager.isSessionActive(context))) {
                val serviceIntent = Intent(context, ProxyService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(serviceIntent)
                } else {
                    context.startService(serviceIntent)
                }
            }
        }
    }
}
