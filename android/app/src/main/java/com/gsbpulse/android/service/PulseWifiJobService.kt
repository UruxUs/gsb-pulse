package com.gsbpulse.android.service

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import com.gsbpulse.android.GsbPulseApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Zero-notification Android JobScheduler background watcher for Auto-Pilot.
 *
 * Wakes silently on Wi-Fi (NETWORK_TYPE_UNMETERED) without needing a locked Foreground Service
 * notification and without hitting Android 15's 6-hour dataSync ForegroundService limit.
 */
class PulseWifiJobService : JobService() {

    companion object {
        private const val JOB_ID_PERIODIC = 2042
        private const val JOB_ID_WIFI_WAKE = 2043

        fun syncSchedule(context: Context, keepBackgroundActive: Boolean) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            if (!keepBackgroundActive) {
                scheduler.cancel(JOB_ID_PERIODIC)
                scheduler.cancel(JOB_ID_WIFI_WAKE)
                return
            }
            val comp = ComponentName(context, PulseWifiJobService::class.java)
            if (scheduler.getPendingJob(JOB_ID_PERIODIC) == null) {
                val periodic = JobInfo.Builder(JOB_ID_PERIODIC, comp)
                    .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                    .setPeriodic(15 * 60 * 1000L)
                    .setPersisted(false)
                    .build()
                runCatching { scheduler.schedule(periodic) }
            }
        }

        fun scheduleNextWifiWakeup(context: Context) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            val comp = ComponentName(context, PulseWifiJobService::class.java)
            val wake = JobInfo.Builder(JOB_ID_WIFI_WAKE, comp)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                .setMinimumLatency(3_000L)
                .build()
            runCatching { scheduler.schedule(wake) }
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var runningJob: Job? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        val app = application as? GsbPulseApp ?: return false
        val engine = app.engine
        val settings = engine.vault.getSettings()
        if (!settings.autoPilot && !settings.showNotificationQuota) {
            QuotaNotificationHelper.cancel(this)
            return false
        }

        runningJob?.cancel()
        runningJob = scope.launch {
            try {
                if (settings.autoPilot) {
                    engine.runAutoPilotCheckSuspend(freshWifiConnect = false)
                } else {
                    engine.refreshNowSuspend(quiet = true)
                }
                engine.syncNotificationNow()
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        runningJob?.cancel()
        return false
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }
}
