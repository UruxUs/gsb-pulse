package com.gsbpulse.android.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.gsbpulse.android.GsbPulseApp
import com.gsbpulse.android.MainActivity
import com.gsbpulse.android.R
import com.gsbpulse.android.data.OverallStatus
import com.gsbpulse.android.data.formatQuotaGb
import com.gsbpulse.android.engine.PulseUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Auto-Pilot Foreground Service:
 * - Watches Wi-Fi network transitions in real time via ConnectivityManager.NetworkCallback
 * - Automatically logs into GSBWIFI when Auto-Pilot is enabled
 * - Displays live remaining quota & quick action buttons in Android's notification shade
 */
class PulseAutoPilotService : Service() {

    companion object {
        const val CHANNEL_ID = "gsb_pulse_autopilot"
        const val NOTIF_ID = 1042
        const val ACTION_START = "com.gsbpulse.android.ACTION_START"
        const val ACTION_STOP = "com.gsbpulse.android.ACTION_STOP"
        const val ACTION_CONNECT = "com.gsbpulse.android.ACTION_CONNECT"
        const val ACTION_REFRESH = "com.gsbpulse.android.ACTION_REFRESH"

        fun start(context: Context) {
            val intent = Intent(context, PulseAutoPilotService::class.java).apply { action = ACTION_START }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, PulseAutoPilotService::class.java).apply { action = ACTION_STOP }
            context.startService(intent)
        }
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null

    private val engine by lazy { (application as GsbPulseApp).engine }
    private val notifManager by lazy { getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager }
    private val connectivityManager by lazy { getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager }

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
        startForegroundCompat(buildNotification(engine.state.value))
        registerWifiWatcher()

        serviceScope.launch {
            // Only refresh the foreground notification when visible notification fields change
            // (prevents 60x/min notify() spam from 1-second liveSessionSeconds ticks!)
            engine.state
                .distinctUntilChangedBy { st ->
                    listOf(
                        st.overallStatus,
                        st.busy,
                        st.busyMessage,
                        st.yieldedToOtherDevice,
                        st.wifi.ssid,
                        st.portal.primaryPackage?.remainingMb?.toInt(),
                        st.portal.primaryPackage?.totalMb?.toInt(),
                    )
                }
                .collectLatest { st ->
                    notifManager.notify(NOTIF_ID, buildNotification(st))
                }
        }
        // Periodic lightweight quota sync while Auto-Pilot service is active (every 4 minutes)
        serviceScope.launch {
            while (isActive) {
                delay(240_000L)
                engine.refreshNow(quiet = true)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_CONNECT -> engine.connectNow(silent = false)
            ACTION_REFRESH -> engine.refreshNow(quiet = true)
            else -> {
                startForegroundCompat(buildNotification(engine.state.value))
                engine.onAutoPilotWifiTrigger()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        wifiCallback?.let { cb ->
            runCatching { connectivityManager.unregisterNetworkCallback(cb) }
        }
        wifiCallback = null
        serviceScope.cancel()
        super.onDestroy()
    }

    // Required on Android 15 (API 35) for foregroundServiceType="dataSync" (6h/24h quota)
    // to stop gracefully instead of throwing RemoteServiceException.
    override fun onTimeout(startId: Int, fgsType: Int) {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "GSB Pulse Auto-Pilot & Canlı Kota",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "GSB Wi-Fi otomatik bağlanma ve bildirim çubuğunda canlı kota takibi"
                setShowBadge(false)
            }
            notifManager.createNotificationChannel(ch)
        }
    }

    private fun registerWifiWatcher() {
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                engine.onAutoPilotWifiTrigger(freshWifiConnect = true)
            }

            override fun onLost(network: Network) {
                engine.onWifiLost()
            }
        }
        wifiCallback = cb
        runCatching { connectivityManager.registerNetworkCallback(req, cb) }
    }

    private fun buildNotification(st: PulseUiState): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val connectIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, PulseAutoPilotService::class.java).apply { action = ACTION_CONNECT },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val refreshIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, PulseAutoPilotService::class.java).apply { action = ACTION_REFRESH },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val primary = st.portal.primaryPackage
        val title = when (st.overallStatus) {
            OverallStatus.CONNECTED -> "GSB Pulse • Bağlı"
            OverallStatus.CONNECTING -> "GSB Pulse • Bağlanıyor…"
            OverallStatus.PORTAL_LOGIN_NEEDED -> "GSB Pulse • Giriş Bekliyor"
            OverallStatus.DNS_BLOCKED -> "GSB Pulse • Özel DNS Engeli"
            OverallStatus.NON_GSB_WIFI -> "GSB Pulse • ${st.wifi.ssid.ifBlank { "Başka Wi-Fi" }}"
            OverallStatus.NO_WIFI -> "GSB Pulse • Wi-Fi Bekleniyor"
        }

        val content = when {
            st.busy && st.busyMessage.isNotBlank() -> st.busyMessage
            st.yieldedToOtherDevice -> "Oturum başka cihazda aktif — bu telefona geçmek için 'Bağlan'a dokunun."
            primary != null -> {
                val daily = primary.dailyBudgetMb?.let { " • ~${formatQuotaGb(it)}/gün" }.orEmpty()
                "Kalan Kota: ${formatQuotaGb(primary.remainingMb)} / ${formatQuotaGb(primary.totalMb)}$daily"
            }
            st.overallStatus == OverallStatus.DNS_BLOCKED -> "İnternet aktif ancak Özel DNS kota bilgisini gizliyor."
            st.overallStatus == OverallStatus.PORTAL_LOGIN_NEEDED -> "GSB Wi-Fi hazır — bağlanmak için dokunun."
            else -> "Auto-Pilot arka planda GSB Wi-Fi bağlantısını izliyor."
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_pulse)
            .setContentTitle(title)
            .setContentText(content)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "Bağlan", connectIntent)
            .addAction(0, "Yenile", refreshIntent)
            .build()
    }
}
