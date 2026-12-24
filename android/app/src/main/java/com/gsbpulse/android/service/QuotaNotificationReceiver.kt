package com.gsbpulse.android.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.gsbpulse.android.GsbPulseApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

class QuotaNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val app = context.applicationContext as? GsbPulseApp ?: return
        val engine = app.engine
        when (intent?.action) {
            QuotaNotificationHelper.ACTION_DISMISS -> {
                engine.onNotificationDismissedByUser()
            }
            QuotaNotificationHelper.ACTION_CONNECT -> {
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        withTimeoutOrNull(25_000L) {
                            engine.connectNowSuspend(silent = false, source = "user")
                            engine.syncNotificationNow()
                        }
                    } finally {
                        pending.finish()
                    }
                }
            }
            QuotaNotificationHelper.ACTION_REFRESH -> {
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        withTimeoutOrNull(25_000L) {
                            engine.refreshNowSuspend(quiet = true)
                            engine.syncNotificationNow()
                        }
                    } finally {
                        pending.finish()
                    }
                }
            }
        }
    }
}
