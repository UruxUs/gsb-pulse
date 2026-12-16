package com.gsbpulse.android.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.gsbpulse.android.GsbPulseApp

class QuotaNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val app = context.applicationContext as? GsbPulseApp ?: return
        val engine = app.engine
        when (intent?.action) {
            QuotaNotificationHelper.ACTION_DISMISS -> {
                engine.onNotificationDismissedByUser()
            }
            QuotaNotificationHelper.ACTION_CONNECT -> {
                engine.connectNow(silent = false)
            }
            QuotaNotificationHelper.ACTION_REFRESH -> {
                engine.refreshNow(quiet = true)
            }
        }
    }
}
