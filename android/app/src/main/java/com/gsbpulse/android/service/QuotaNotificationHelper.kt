package com.gsbpulse.android.service

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.gsbpulse.android.MainActivity
import com.gsbpulse.android.R
import com.gsbpulse.android.data.OverallStatus
import com.gsbpulse.android.data.formatQuotaGb
import com.gsbpulse.android.engine.PulseUiState

/**
 * Strictly GSB-only, ALWAYS swipe-dismissable Live Quota notification manager.
 *
 * Guarantees:
 * - Never tied to a Foreground Service -> 100% swipe-dismissable on Android 8..15 & all OEM ROMs.
 * - Never shown unless actively on a confirmed GSB network (or captive portal) AND user enabled it.
 * - Automatically removed the moment Wi-Fi leaves GSB, session ends, or toggle is turned off.
 * - Tracks user swipe-dismissal via deleteIntent so it never reappears on its own.
 */
object QuotaNotificationHelper {
    const val CHANNEL_ID = "gsb_pulse_quota_v2"
    const val NOTIF_ID = 1042

    const val ACTION_CONNECT = "com.gsbpulse.android.NOTIF_CONNECT"
    const val ACTION_REFRESH = "com.gsbpulse.android.NOTIF_REFRESH"
    const val ACTION_DISMISS = "com.gsbpulse.android.NOTIF_DISMISS"

    fun isConfirmedGsbContext(st: PulseUiState): Boolean {
        if (!st.wifi.connected) return false
        return st.portal.authenticated ||
            st.portal.reachable ||
            st.wifi.isGsbNetwork ||
            st.internet.captivePortal
    }

    fun sync(context: Context, st: PulseUiState, userDismissed: Boolean) {
        if (!st.settings.showNotificationQuota || userDismissed || !isConfirmedGsbContext(st)) {
            cancel(context)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        ensureChannel(nm)

        val openIntent = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val connectIntent = PendingIntent.getBroadcast(
            context,
            1,
            Intent(context, QuotaNotificationReceiver::class.java).apply { action = ACTION_CONNECT },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val refreshIntent = PendingIntent.getBroadcast(
            context,
            2,
            Intent(context, QuotaNotificationReceiver::class.java).apply { action = ACTION_REFRESH },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val dismissIntent = PendingIntent.getBroadcast(
            context,
            3,
            Intent(context, QuotaNotificationReceiver::class.java).apply { action = ACTION_DISMISS },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val primary = st.portal.primaryPackage
        val title = when (st.overallStatus) {
            OverallStatus.CONNECTED -> "GSB Pulse • Bağlı"
            OverallStatus.CONNECTING -> "GSB Pulse • Bağlanıyor…"
            OverallStatus.PORTAL_LOGIN_NEEDED -> "GSB Pulse • Giriş Bekliyor"
            OverallStatus.DNS_BLOCKED -> "GSB Pulse • Özel DNS Engeli"
            else -> "GSB Pulse"
        }

        val content = when {
            st.busy && st.busyMessage.isNotBlank() -> st.busyMessage
            st.yieldedToOtherDevice -> "Oturum başka cihazda aktif — geçmek için 'Bağlan'a dokunun."
            primary != null -> {
                val daily = primary.dailyBudgetMb?.let { " • ~${formatQuotaGb(it)}/gün" }.orEmpty()
                val socialSuffix = if (st.portal.socialPackage?.let { it.totalMb > 0.0 && it.remainingMb <= 1.0 } == true) {
                    " • Sosyal Bitti"
                } else {
                    ""
                }
                "Kalan Kota: ${formatQuotaGb(primary.remainingMb)} / ${formatQuotaGb(primary.totalMb)}$daily$socialSuffix"
            }
            st.overallStatus == OverallStatus.DNS_BLOCKED -> "İnternet aktif ancak Özel DNS kota bilgisini gizliyor."
            st.vpnBlocksQuota -> "İnternet aktif ancak VPN/WARP kotayı gizliyor."
            st.overallStatus == OverallStatus.PORTAL_LOGIN_NEEDED -> "GSB Wi-Fi hazır — bağlanmak için dokunun."
            else -> "GSB Wi-Fi aktif."
        }

        val notif = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_pulse)
            .setContentTitle(title)
            .setContentText(content)
            .setOngoing(false) // Always swipe-dismissable on every Android version!
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .setDeleteIntent(dismissIntent)
            .addAction(0, "Bağlan", connectIntent)
            .addAction(0, "Yenile", refreshIntent)
            .addAction(0, "Kapat", dismissIntent)
            .build()

        runCatching { nm.notify(NOTIF_ID, notif) }
    }

    fun cancel(context: Context) {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        runCatching { nm.cancel(NOTIF_ID) }
    }

    private fun ensureChannel(nm: NotificationManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "GSB Pulse Canlı Kota",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Yalnızca GSB Wi-Fi bağlıyken görünen, kaydırılarak silinebilir kota bildirimi"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }
}
