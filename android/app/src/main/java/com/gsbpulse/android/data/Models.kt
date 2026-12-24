package com.gsbpulse.android.data

import kotlinx.serialization.Serializable

@Serializable
enum class AppTheme(val label: String, val subtitle: String) {
    KOMUTA("Komuta", "Mat arduvaz, sıcak pirinç ve zeytin tonları"),
    KAGIT("Kâğıt", "Gündüz okunaklı arşiv kâğıdı görünümü"),
    FOSFOR("Fosfor", "Nostaljik yeşil konsol görünümü"),
    GRAFIT("Grafit", "Nötr koyu gri, sade düz görünüm"),
}

@Serializable
enum class UiMode(val label: String) {
    SIMPLE("Sade"),
    ADVANCED("Gelişmiş"),
}

@Serializable
enum class OtherDevicePolicy(val code: String, val label: String) {
    ASK("ask", "Bana Sor"),
    AUTO("auto", "Otomatik At"),
    NEVER("never", "Dokunma"),
}

enum class OverallStatus {
    CONNECTED,
    PORTAL_LOGIN_NEEDED,
    NO_WIFI,
    NON_GSB_WIFI,
    CONNECTING,
    DNS_BLOCKED,
}

data class QuotaPackage(
    val packageType: String,
    val totalMb: Double,
    val remainingMb: Double,
    val usedMb: Double,
    val percentRemaining: Double,
    val percentUsed: Double,
    val startDate: String = "",
    val endDate: String = "",
    val remainingTime: String = "",
    val remainingDays: Double? = null,
    val dailyBudgetMb: Double? = null,
)

data class PortalStatus(
    val reachable: Boolean,
    val authenticated: Boolean,
    val ownerName: String = "",
    val sessionTimeText: String = "",
    val sessionSeconds: Int = 0,
    val loginTime: String = "",
    val portalVersion: String = "",
    val packages: List<QuotaPackage> = emptyList(),
    val fetchedAtMs: Long = System.currentTimeMillis(),
    val error: String = "",
) {
    val primaryPackage: QuotaPackage?
        get() {
            if (packages.isEmpty()) return null
            return packages.firstOrNull { pkg ->
                val low = pkg.packageType.lowercase()
                low in setOf("total", "toplam", "genel", "ana paket", "genel kota")
            } ?: packages.maxByOrNull { it.totalMb }
        }

    val socialPackage: QuotaPackage?
        get() = packages.firstOrNull { pkg ->
            val low = pkg.packageType.lowercase()
            "social" in low || "sosyal" in low
        }
}

data class PendingKickContext(
    val cookies: Map<String, String>,
    val actionUrl: String,
    val refererUrl: String,
    val formName: String,
    val sourceId: String,
    val buttonName: String,
    val viewState: String,
    val hiddenInputs: Map<String, String>,
    val deviceSummary: String,
    val createdAtMs: Long = System.currentTimeMillis(),
    val tc: String = "",
    val password: String = "",
)

enum class LoginOutcome {
    CONNECTED,
    ALREADY_CONNECTED,
    NEEDS_KICK_CONFIRMATION,
    OTHER_DEVICE_CONNECTED,
    INVALID_CREDENTIALS,
    CAPTCHA_REQUIRED,
    SURVEY_REQUIRED,
    SSL_ERROR,
    UNREACHABLE,
    ERROR,
}

data class LoginResult(
    val outcome: LoginOutcome,
    val message: String,
    val attempts: Int = 0,
    val kickedOtherDevice: Boolean = false,
    val portalStatus: PortalStatus? = null,
    val pendingKick: PendingKickContext? = null,
    val deviceSummary: String = "",
    val sslErrorDetail: String = "",
)

data class WifiInfoState(
    val connected: Boolean = false,
    val ssid: String = "",
    val bssid: String = "",
    val signalPercent: Int = 0,
    val rssiDbm: Int = -100,
    val frequencyMhz: Int = 0,
    val band: String = "",
    val linkSpeedMbps: Int = 0,
    val isGsbNetwork: Boolean = false,
    val privateDnsActive: Boolean = false,
    val privateDnsServer: String = "",
    val vpnActive: Boolean = false,
    val dnsServers: List<String> = emptyList(),
    val hasWifiNetworkHandle: Boolean = false,
)

data class InternetProbe(
    val online: Boolean = false,
    val captivePortal: Boolean = false,
    val latencyMs: Int? = null,
)

data class AccessPointItem(
    val ssid: String,
    val bssid: String,
    val signalPercent: Int,
    val rssiDbm: Int,
    val frequencyMhz: Int,
    val channel: Int,
    val band: String,
    val is5Ghz: Boolean,
    val standard: String,
    val isGsb: Boolean,
    val isCurrent: Boolean,
    val score: Int,
    val recommended: Boolean,
    val radarX: Float,
    val radarY: Float,
)

data class SpeedTestResult(
    val running: Boolean = false,
    val stage: String = "",
    val downloadMbps: Double? = null,
    val uploadMbps: Double? = null,
    val pingMs: Int? = null,
    val dataUsedMb: Double = 0.0,
    val error: String = "",
)

@Serializable
data class StoredAccount(
    val id: String,
    val label: String,
    val tc: String,
    val password: String,
    val lastOwnerName: String = "",
    val lastRemainingMb: Double? = null,
    val lastTotalMb: Double? = null,
    val lastSyncMs: Long? = null,
)

data class AccountSafe(
    val id: String,
    val label: String,
    val tcMasked: String,
    val isActive: Boolean,
    val lastOwnerName: String = "",
    val lastRemainingMb: Double? = null,
    val lastTotalMb: Double? = null,
    val lastSyncMs: Long? = null,
)

@Serializable
data class AppSettings(
    val theme: AppTheme = AppTheme.KOMUTA,
    val uiMode: UiMode = UiMode.ADVANCED,
    val otherDevicePolicy: OtherDevicePolicy = OtherDevicePolicy.ASK,
    val autoPilot: Boolean = false,
    val peakHourMode: Boolean = true,
    val lowQuotaAlertGb: Double = 2.0,
    val showNotificationQuota: Boolean = true,
    val autoCheckUpdates: Boolean = true,
    val allowInsecureSsl: Boolean = false,
    val radarNoticeDismissed: Boolean = false,
)

data class UpdateCheckState(
    val checking: Boolean = false,
    val checked: Boolean = false,
    val hasUpdate: Boolean = false,
    val latestVersion: String = "",
    val releaseUrl: String = "",
    val message: String = "",
)

data class LogEntry(
    val timestamp: String,
    val level: String, // "info" | "warn" | "error" | "ok"
    val message: String,
)

fun maskTc(tc: String): String {
    val clean = tc.trim()
    if (clean.length < 5) return "***"
    return clean.take(3) + "*".repeat((clean.length - 5).coerceAtLeast(1)) + clean.takeLast(2)
}

fun formatQuotaGb(mb: Double?): String {
    if (mb == null) return "—"
    return if (mb >= 1024.0) {
        String.format(java.util.Locale.US, "%.2f GB", mb / 1024.0)
    } else {
        String.format(java.util.Locale.US, "%.0f MB", mb)
    }
}

fun formatDurationHms(totalSeconds: Int): String {
    val s = totalSeconds.coerceAtLeast(0)
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return String.format(java.util.Locale.US, "%02d:%02d:%02d", h, m, sec)
}
