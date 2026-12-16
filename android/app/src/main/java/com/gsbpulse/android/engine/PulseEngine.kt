package com.gsbpulse.android.engine

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.Build
import com.gsbpulse.android.BuildConfig
import com.gsbpulse.android.data.AccessPointItem
import com.gsbpulse.android.data.AccountSafe
import com.gsbpulse.android.data.AppSettings
import com.gsbpulse.android.data.AppTheme
import com.gsbpulse.android.data.InternetProbe
import com.gsbpulse.android.data.LogEntry
import com.gsbpulse.android.data.LoginOutcome
import com.gsbpulse.android.data.OtherDevicePolicy
import com.gsbpulse.android.data.OverallStatus
import com.gsbpulse.android.data.PendingKickContext
import com.gsbpulse.android.data.PortalStatus
import com.gsbpulse.android.data.SpeedTestResult
import com.gsbpulse.android.data.UiMode
import com.gsbpulse.android.data.UpdateCheckState
import com.gsbpulse.android.data.WifiInfoState
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import com.gsbpulse.android.network.SpeedTester
import com.gsbpulse.android.network.WifiNetworkBinder
import com.gsbpulse.android.portal.GsbPortalClient
import com.gsbpulse.android.radar.WifiRadarScanner
import com.gsbpulse.android.service.PulseWifiJobService
import com.gsbpulse.android.service.QuotaNotificationHelper
import com.gsbpulse.android.vault.SecureVault
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ToastMessage(
    val id: Long = System.currentTimeMillis(),
    val text: String,
    val isError: Boolean = false,
)

data class PulseUiState(
    val overallStatus: OverallStatus = OverallStatus.NO_WIFI,
    val busy: Boolean = false,
    val busyMessage: String = "",
    val wifi: WifiInfoState = WifiInfoState(),
    val internet: InternetProbe = InternetProbe(),
    val portal: PortalStatus = PortalStatus(reachable = false, authenticated = false),
    val dnsBlocksQuota: Boolean = false,
    val vpnBlocksQuota: Boolean = false,
    val accounts: List<AccountSafe> = emptyList(),
    val settings: AppSettings = AppSettings(),
    val isHardwareEncrypted: Boolean = true,
    val pendingKick: PendingKickContext? = null,
    val captchaNeeded: Boolean = false,
    val sslErrorActive: Boolean = false,
    val sslErrorDetail: String = "",
    val yieldedToOtherDevice: Boolean = false,
    val yieldMessage: String = "",
    val radarScanning: Boolean = false,
    val radarAps: List<AccessPointItem> = emptyList(),
    val radarError: String = "",
    val speedTest: SpeedTestResult = SpeedTestResult(),
    val updateCheck: UpdateCheckState = UpdateCheckState(),
    val autoLogoutAtMs: Long? = null,
    val autoLogoutRemainingSec: Int? = null,
    val liveSessionSeconds: Int = 0,
    val logs: List<LogEntry> = emptyList(),
    val toast: ToastMessage? = null,
)

class PulseEngine(context: Context) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val vault = SecureVault(appContext)
    val binder = WifiNetworkBinder(appContext)
    val radarScanner = WifiRadarScanner(appContext)
    val speedTester = SpeedTester(binder)
    val portalClient = GsbPortalClient(appContext, binder) { lvl, msg -> addLog(lvl, msg) }

    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.ROOT)

    private val _state = MutableStateFlow(
        PulseUiState(
            accounts = vault.listAccountsSafe(),
            settings = vault.getSettings(),
            isHardwareEncrypted = vault.isHardwareEncrypted,
        )
    )
    val state: StateFlow<PulseUiState> = _state.asStateFlow()

    private var tickerJob: Job? = null
    private var autoLogoutJob: Job? = null
    private var lastAutoPilotAttemptMs: Long = 0L
    private var lastConnectedAtMs: Long = 0L
    private var sslCooldownUntilMs: Long = 0L
    private var lastResumeRefreshMs: Long = 0L
    private var lowQuotaAlertedSession: Boolean = false
    @Volatile
    private var notificationDismissedByUser: Boolean = false

    private val connectivityManager =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    init {
        addLog("info", "GSB Pulse Android başlatıldı (Android Keystore ${if (vault.isHardwareEncrypted) "aktif" else "yedek"}).")
        PulseWifiJobService.syncSchedule(appContext, vault.getSettings().autoPilot)
        startNotificationObserver()
        registerWifiWatcher()
        startLiveTicker()
        refreshNow(quiet = true)
    }

    private fun startNotificationObserver() {
        scope.launch {
            _state
                .distinctUntilChangedBy { st ->
                    listOf(
                        st.overallStatus,
                        st.busy,
                        st.busyMessage,
                        st.yieldedToOtherDevice,
                        st.vpnBlocksQuota,
                        st.wifi.connected,
                        st.wifi.isGsbNetwork,
                        st.internet.captivePortal,
                        st.portal.authenticated,
                        st.portal.reachable,
                        st.portal.primaryPackage?.remainingMb?.toInt(),
                        st.portal.primaryPackage?.totalMb?.toInt(),
                        st.settings.showNotificationQuota,
                    )
                }
                .collectLatest { st ->
                    QuotaNotificationHelper.sync(appContext, st, notificationDismissedByUser)
                }
        }
    }

    private fun registerWifiWatcher() {
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                notificationDismissedByUser = false
                if (vault.getSettings().autoPilot) {
                    onAutoPilotWifiTrigger(freshWifiConnect = true)
                } else {
                    refreshNow(quiet = true)
                }
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) &&
                    vault.getSettings().autoPilot
                ) {
                    onAutoPilotWifiTrigger(freshWifiConnect = false)
                }
            }

            override fun onLost(network: Network) {
                onWifiLost()
            }
        }
        runCatching { connectivityManager.registerNetworkCallback(req, cb) }
    }

    fun onNotificationDismissedByUser() {
        notificationDismissedByUser = true
        QuotaNotificationHelper.cancel(appContext)
    }

    fun setAutoPilotEnabled(enabled: Boolean) {
        updateSettings { it.copy(autoPilot = enabled) }
        PulseWifiJobService.syncSchedule(appContext, enabled)
        if (enabled) {
            onAutoPilotWifiTrigger(freshWifiConnect = false)
            showToast("Auto-Pilot açıldı — GSB bağlantısı kopunca otomatik yenilenecek.")
        } else {
            showToast("Auto-Pilot kapatıldı.")
        }
    }

    fun setNotificationQuotaEnabled(enabled: Boolean) {
        updateSettings { it.copy(showNotificationQuota = enabled) }
        notificationDismissedByUser = false
        QuotaNotificationHelper.sync(appContext, _state.value, userDismissed = false)
        showToast(
            if (enabled) "Canlı kota bildirimi açıldı (yalnızca GSB Wi-Fi'de görünür)."
            else "Canlı kota bildirimi kapatıldı.",
        )
    }

    private fun startLiveTicker() {
        tickerJob?.cancel()
        tickerJob = scope.launch {
            var ticks = 0
            while (isActive) {
                delay(1000L)
                ticks++
                val cur = _state.value
                val nowMs = System.currentTimeMillis()
                val nextSession = if (cur.portal.authenticated && cur.portal.sessionSeconds >= 0) {
                    val elapsed = ((nowMs - cur.portal.fetchedAtMs) / 1000L).toInt().coerceAtLeast(0)
                    cur.portal.sessionSeconds + elapsed
                } else {
                    cur.liveSessionSeconds
                }
                val nextLogoutRem = cur.autoLogoutAtMs?.let { target ->
                    ((target - nowMs) / 1000L).toInt().coerceAtLeast(0)
                }
                if (nextSession != cur.liveSessionSeconds || nextLogoutRem != cur.autoLogoutRemainingSec) {
                    _state.update {
                        it.copy(
                            liveSessionSeconds = nextSession,
                            autoLogoutRemainingSec = nextLogoutRem,
                        )
                    }
                }
                // Periodic lightweight quota sync every 90s while app process is alive & Wi-Fi connected
                if (ticks % 90 == 0 && !cur.busy && cur.wifi.connected) {
                    refreshNow(quiet = true)
                }
            }
        }
    }

    fun onAppResumed() {
        val now = System.currentTimeMillis()
        if (now - lastResumeRefreshMs < 4_000L) return
        if (_state.value.busy) return
        lastResumeRefreshMs = now
        refreshNow(quiet = true)
    }

    fun addLog(level: String, message: String) {
        val ts = timeFmt.format(Date())
        val entry = LogEntry(ts, level, message)
        _state.update { st ->
            val next = (st.logs + entry).takeLast(180)
            st.copy(logs = next)
        }
    }

    fun clearLogs() {
        _state.update { it.copy(logs = emptyList()) }
    }

    fun showToast(text: String, isError: Boolean = false) {
        _state.update { it.copy(toast = ToastMessage(text = text, isError = isError)) }
    }

    fun dismissToast() {
        _state.update { it.copy(toast = null) }
    }

    private fun computeOverallStatus(
        busy: Boolean,
        wifi: WifiInfoState,
        internet: InternetProbe,
        portal: PortalStatus,
    ): Triple<OverallStatus, Boolean, Boolean> {
        if (busy) return Triple(OverallStatus.CONNECTING, false, false)
        if (!wifi.connected) return Triple(OverallStatus.NO_WIFI, false, false)

        val isLikelyGsb = wifi.isGsbNetwork || portal.reachable || internet.captivePortal
        val dnsBlocks = !portal.reachable && internet.online && wifi.privateDnsActive
        val vpnBlocks = !portal.reachable && internet.online && wifi.vpnActive && !dnsBlocks

        val overall = when {
            portal.authenticated -> OverallStatus.CONNECTED
            dnsBlocks -> OverallStatus.DNS_BLOCKED
            internet.online && (wifi.isGsbNetwork || wifi.ssid.isBlank()) -> OverallStatus.CONNECTED
            internet.captivePortal || portal.reachable -> OverallStatus.PORTAL_LOGIN_NEEDED
            wifi.isGsbNetwork -> OverallStatus.PORTAL_LOGIN_NEEDED
            !isLikelyGsb && wifi.ssid.isNotBlank() -> OverallStatus.NON_GSB_WIFI
            else -> OverallStatus.PORTAL_LOGIN_NEEDED
        }
        return Triple(overall, dnsBlocks, vpnBlocks)
    }

    fun refreshNow(quiet: Boolean = false) {
        scope.launch {
            if (!quiet) {
                _state.update { it.copy(busy = true, busyMessage = "Bağlantı ve kota kontrol ediliyor…") }
            }
            val settings = vault.getSettings()
            val wifi = binder.getWifiInfoState()
            val probe = if (wifi.connected) binder.probeInternet() else InternetProbe()
            val rawPortal = if (wifi.connected) portalClient.fetchStatus(allowInsecureSsl = settings.allowInsecureSsl) else PortalStatus(false, false)

            val isSslCertErr = rawPortal.error.startsWith("SSL_CERT_ERROR:")
            val sslDetailFromRefresh = if (isSslCertErr) rawPortal.error.removePrefix("SSL_CERT_ERROR:").trim() else ""
            val portal = if (isSslCertErr) {
                rawPortal.copy(error = "Portal SSL sertifikası doğrulanamadı.")
            } else {
                rawPortal
            }

            val wasAuth = _state.value.portal.authenticated
            val nowMs = System.currentTimeMillis()
            if (portal.authenticated) {
                if (!wasAuth) {
                    lastConnectedAtMs = nowMs
                    lowQuotaAlertedSession = false
                }
                vault.getActiveAccountId()?.let { accId ->
                    val prim = portal.primaryPackage
                    vault.updateAccountQuotaSnapshot(
                        accountId = accId,
                        ownerName = portal.ownerName,
                        remainingMb = prim?.remainingMb,
                        totalMb = prim?.totalMb,
                    )
                    if (prim != null && !lowQuotaAlertedSession && (prim.remainingMb / 1024.0) < settings.lowQuotaAlertGb) {
                        lowQuotaAlertedSession = true
                        addLog("warn", "Düşük kota uyarısı: Kalan genel kota ${com.gsbpulse.android.data.formatQuotaGb(prim.remainingMb)}.")
                        if (!quiet) showToast("Dikkat: Kalan kotanız ${com.gsbpulse.android.data.formatQuotaGb(prim.remainingMb)}!", isError = true)
                    }
                }
            }

            // Detect rapid external disconnect shortly after connecting (e.g., old PC v2.0.0 Auto-Pilot kickback)
            val rapidDropDetected = wasAuth && !portal.authenticated && wifi.connected && !probe.online &&
                (lastConnectedAtMs > 0L && (nowMs - lastConnectedAtMs) < 120_000L)

            val (overall, dnsBlocks, vpnBlocks) = computeOverallStatus(false, wifi, probe, portal)
            _state.update {
                it.copy(
                    overallStatus = overall,
                    busy = false,
                    busyMessage = "",
                    wifi = wifi,
                    internet = probe,
                    portal = portal,
                    dnsBlocksQuota = dnsBlocks,
                    vpnBlocksQuota = vpnBlocks,
                    sslErrorActive = when {
                        portal.authenticated -> false
                        isSslCertErr -> true
                        else -> it.sslErrorActive
                    },
                    sslErrorDetail = when {
                        portal.authenticated -> ""
                        isSslCertErr -> sslDetailFromRefresh
                        else -> it.sslErrorDetail
                    },
                    accounts = vault.listAccountsSafe(),
                    liveSessionSeconds = portal.sessionSeconds,
                    yieldedToOtherDevice = when {
                        portal.authenticated -> false
                        rapidDropDetected -> true
                        else -> it.yieldedToOtherDevice
                    },
                    yieldMessage = when {
                        portal.authenticated -> ""
                        rapidDropDetected -> "Bağlandıktan kısa süre sonra oturum düştü — başka bir cihazınız (örn. eski GSB Pulse PC sürümü) 'Otomatik At' ile devralmış olabilir. Paslaşmayı önlemek için Auto-Pilot beklemeye alındı."
                        else -> it.yieldMessage
                    },
                )
            }
            if (rapidDropDetected) {
                addLog("warn", "Hızlı oturum düşüşü algılandı (muhtemel cihaz çakışması); Auto-Pilot paslaşmayı önlemek için duraklatıldı.")
            } else if (!isSslCertErr && shouldAutoPilotAttemptLogin(
                    autoPilot = settings.autoPilot,
                    wifi = wifi,
                    probe = probe,
                    portal = portal,
                    yielded = _state.value.yieldedToOtherDevice,
                    freshWifiConnect = false,
                )
            ) {
                // Confirmed captive portal or reachable unauthenticated portal while offline -> Auto-Pilot reconnect!
                onAutoPilotWifiTrigger(freshWifiConnect = false)
            }
            if (!quiet) {
                when {
                    portal.authenticated -> showToast("Kota ve oturum güncellendi.")
                    isSslCertErr -> showToast("Portal SSL sertifikası doğrulanamadı.", isError = true)
                    dnsBlocks -> showToast("İnternet var ama Özel DNS portalı engelliyor.", isError = true)
                    vpnBlocks -> showToast("İnternet var ama aktif VPN/WARP kotayı gizliyor.", isError = true)
                    !wifi.connected -> showToast("Wi-Fi bağlantısı yok.", isError = true)
                    portal.error.isNotBlank() -> showToast(portal.error, isError = true)
                    else -> showToast("GSB Wi-Fi oturumu kapalı, giriş yapabilirsiniz.")
                }
            }
        }
    }

    fun connectNow(silent: Boolean = false, source: String = "user") {
        scope.launch {
            connectNowSuspend(silent = silent, source = source)
        }
    }

    private suspend fun connectNowSuspend(silent: Boolean = false, source: String = "user") {
        if (_state.value.busy) return
        if (source == "user") {
            notificationDismissedByUser = false
        }

        val creds = vault.getActiveCredentials()
        if (creds == null) {
            if (!silent) showToast("Önce Hesaplar bölümünden GSB hesabınızı ekleyin.", isError = true)
            addLog("warn", "Kayıtlı hesap bulunmadığı için giriş başlatılamadı.")
            return
        }
            val (accId, tc, pw) = creds
            val settings = vault.getSettings()
            val isAutoPilot = source == "autopilot"

            // Anti-ping-pong rule: background Auto-Pilot NEVER kicks another active device!
            val effectivePolicy = if (isAutoPilot) OtherDevicePolicy.NEVER else settings.otherDevicePolicy

            _state.update {
                it.copy(
                    busy = true,
                    busyMessage = "GSB Wi-Fi bağlantısı başlatılıyor…",
                    overallStatus = OverallStatus.CONNECTING,
                    captchaNeeded = false,
                    sslErrorActive = false,
                    sslErrorDetail = "",
                    yieldedToOtherDevice = if (!isAutoPilot) false else it.yieldedToOtherDevice,
                    yieldMessage = if (!isAutoPilot) "" else it.yieldMessage,
                )
            }

            val res = portalClient.login(
                tc = tc,
                password = pw,
                otherDevicePolicy = effectivePolicy,
                maxRetries = if (settings.peakHourMode) 6 else 3,
                peakHourMode = settings.peakHourMode,
                allowInsecureSsl = settings.allowInsecureSsl,
                progressCb = { msg ->
                    _state.update { it.copy(busyMessage = msg) }
                },
            )

            val wifi = binder.getWifiInfoState()
            val probe = if (res.outcome == LoginOutcome.CONNECTED || res.outcome == LoginOutcome.ALREADY_CONNECTED) {
                binder.probeInternet()
            } else {
                _state.value.internet
            }
            val portal = res.portalStatus ?: _state.value.portal
            val nowMs = System.currentTimeMillis()

            if (res.outcome == LoginOutcome.CONNECTED || res.outcome == LoginOutcome.ALREADY_CONNECTED) {
                lastConnectedAtMs = nowMs
            }
            if (res.outcome == LoginOutcome.SSL_ERROR) {
                sslCooldownUntilMs = nowMs + 300_000L // 5 min cooldown on rogue/broken cert
            }

            if (portal.authenticated) {
                val prim = portal.primaryPackage
                vault.updateAccountQuotaSnapshot(accId, portal.ownerName, prim?.remainingMb, prim?.totalMb)
            }

            // Detect Auto-Pilot hitting max-device -> politely yield to the other device!
            val yieldedNow = isAutoPilot && res.outcome == LoginOutcome.OTHER_DEVICE_CONNECTED
            val rapidKickback = yieldedNow && (lastConnectedAtMs > 0L && (nowMs - lastConnectedAtMs) < 120_000L)
            val yieldText = when {
                rapidKickback ->
                    "Bağlandıktan kısa süre sonra başka bir cihaz oturumu aldı. Bilgisayarınızda eski bir GSB Pulse sürümü 'Otomatik At' ile çalışıyor olabilir — paslaşmayı önlemek için Auto-Pilot duraklatıldı."
                yieldedNow ->
                    "Oturum şu anda başka bir cihazınızda aktif görünüyor. Çakışma olmaması için Auto-Pilot beklemeye alındı — bu telefona geçmek için 'Tek Tıkla Bağlan'a dokunun."
                else -> ""
            }

            val (overall, dnsBlocks, vpnBlocks) = computeOverallStatus(false, wifi, probe, portal)
            _state.update {
                it.copy(
                    overallStatus = overall,
                    busy = false,
                    busyMessage = "",
                    wifi = wifi,
                    internet = probe,
                    portal = portal,
                    dnsBlocksQuota = dnsBlocks,
                    vpnBlocksQuota = vpnBlocks,
                    accounts = vault.listAccountsSafe(),
                    pendingKick = if (res.outcome == LoginOutcome.NEEDS_KICK_CONFIRMATION) res.pendingKick else null,
                    captchaNeeded = res.outcome == LoginOutcome.CAPTCHA_REQUIRED,
                    sslErrorActive = res.outcome == LoginOutcome.SSL_ERROR,
                    sslErrorDetail = if (res.outcome == LoginOutcome.SSL_ERROR) res.sslErrorDetail else "",
                    yieldedToOtherDevice = if (yieldedNow) true else if (portal.authenticated) false else it.yieldedToOtherDevice,
                    yieldMessage = if (yieldedNow) yieldText else if (portal.authenticated) "" else it.yieldMessage,
                    liveSessionSeconds = portal.sessionSeconds,
                )
            }

            val logLvl = when (res.outcome) {
                LoginOutcome.CONNECTED, LoginOutcome.ALREADY_CONNECTED -> "ok"
                LoginOutcome.NEEDS_KICK_CONFIRMATION, LoginOutcome.OTHER_DEVICE_CONNECTED -> "warn"
                else -> "error"
            }
            addLog(logLvl, if (yieldedNow) yieldText else res.message)
            if (!silent || res.outcome == LoginOutcome.CONNECTED || yieldedNow) {
                showToast(
                    if (yieldedNow) "Başka cihaz aktif — Auto-Pilot paslaşmayı önlemek için beklemeye alındı." else res.message,
                    isError = res.outcome !in setOf(LoginOutcome.CONNECTED, LoginOutcome.ALREADY_CONNECTED, LoginOutcome.NEEDS_KICK_CONFIRMATION, LoginOutcome.OTHER_DEVICE_CONNECTED),
                )
            }
    }

    /**
     * Triggered by Auto-Pilot (NetworkCallback / periodic ticker / JobScheduler) when on GSB Wi-Fi.
     */
    fun onAutoPilotWifiTrigger(freshWifiConnect: Boolean = false) {
        scope.launch {
            runAutoPilotCheckSuspend(freshWifiConnect = freshWifiConnect)
        }
    }

    suspend fun runAutoPilotCheckSuspend(freshWifiConnect: Boolean = false) {
        val now = System.currentTimeMillis()
        if (freshWifiConnect) {
            // User walked away & reconnected to Wi-Fi fresh -> clear old yielded pause & dismissal
            notificationDismissedByUser = false
            _state.update { it.copy(yieldedToOtherDevice = false, yieldMessage = "") }
        }
        if (_state.value.yieldedToOtherDevice) return
        if (now < sslCooldownUntilMs) return
        if (now - lastAutoPilotAttemptMs < 18_000L) return
        val settings = vault.getSettings()
        if (!settings.autoPilot) return

        val wifi = binder.getWifiInfoState()
        if (!wifi.connected) {
            QuotaNotificationHelper.cancel(appContext)
            return
        }
        val probe = binder.probeInternet()
        if (probe.online) {
            refreshNow(quiet = true)
            return
        }
        val portalSnapshot = if (probe.captivePortal || freshWifiConnect) {
            _state.value.portal
        } else {
            portalClient.fetchStatus(allowInsecureSsl = settings.allowInsecureSsl)
        }
        if (shouldAutoPilotAttemptLogin(
                autoPilot = settings.autoPilot,
                wifi = wifi,
                probe = probe,
                portal = portalSnapshot,
                yielded = _state.value.yieldedToOtherDevice,
                freshWifiConnect = freshWifiConnect,
            )
        ) {
            lastAutoPilotAttemptMs = System.currentTimeMillis()
            addLog("info", "Auto-Pilot: Captive portal / oturum düşüşü algılandı, başka cihazı atmadan yeniden bağlanılıyor…")
            connectNowSuspend(silent = true, source = "autopilot")
        } else if (!wifi.isGsbNetwork && !probe.captivePortal && !portalSnapshot.reachable) {
            QuotaNotificationHelper.cancel(appContext)
        }
    }

    companion object {
        /**
         * Pure decision guard matching desktop core/monitor.py:
         * - NEVER attempts login when internet is online or session is already authenticated.
         * - NEVER loops blindly when the portal is unreachable (e.g., DNS/VPN/outage) and no captive portal exists.
         * - Triggers ONLY on confirmed captive portal, reachable unauthenticated portal, or fresh offline GSB join.
         */
        fun shouldAutoPilotAttemptLogin(
            autoPilot: Boolean,
            wifi: WifiInfoState,
            probe: InternetProbe,
            portal: PortalStatus,
            yielded: Boolean,
            freshWifiConnect: Boolean,
        ): Boolean {
            if (!autoPilot || !wifi.connected || yielded) return false
            if (probe.online || portal.authenticated) return false
            if (probe.captivePortal) return true
            if (portal.reachable && !portal.authenticated) return true
            return freshWifiConnect && wifi.isGsbNetwork && !wifi.vpnActive
        }
    }

    fun onWifiLost() {
        notificationDismissedByUser = false
        QuotaNotificationHelper.cancel(appContext)
        _state.update { it.copy(yieldedToOtherDevice = false, yieldMessage = "") }
        if (vault.getSettings().autoPilot) {
            PulseWifiJobService.scheduleNextWifiWakeup(appContext)
        }
        refreshNow(quiet = true)
    }

    fun confirmKick(rememberAuto: Boolean) {
        val pending = _state.value.pendingKick ?: return
        if (rememberAuto) {
            updateSettings { it.copy(otherDevicePolicy = OtherDevicePolicy.AUTO) }
        }
        val allowInsecure = vault.getSettings().allowInsecureSsl
        _state.update {
            it.copy(
                pendingKick = null,
                busy = true,
                busyMessage = "Diğer cihazın oturumu sonlandırılıyor…",
                overallStatus = OverallStatus.CONNECTING,
                yieldedToOtherDevice = false,
                yieldMessage = "",
            )
        }
        scope.launch {
            val res = portalClient.completeKickAndLogin(pending, allowInsecureSsl = allowInsecure) { msg ->
                _state.update { it.copy(busyMessage = msg) }
            }
            if (res.outcome == LoginOutcome.CONNECTED || res.outcome == LoginOutcome.ALREADY_CONNECTED) {
                lastConnectedAtMs = System.currentTimeMillis()
            }
            val wifi = binder.getWifiInfoState()
            val probe = binder.probeInternet()
            val portal = res.portalStatus ?: portalClient.fetchStatus(allowInsecureSsl = allowInsecure)
            val (overall, dnsBlocks, vpnBlocks) = computeOverallStatus(false, wifi, probe, portal)
            _state.update {
                it.copy(
                    overallStatus = overall,
                    busy = false,
                    busyMessage = "",
                    wifi = wifi,
                    internet = probe,
                    portal = portal,
                    dnsBlocksQuota = dnsBlocks,
                    vpnBlocksQuota = vpnBlocks,
                    liveSessionSeconds = portal.sessionSeconds,
                )
            }
            showToast(res.message, isError = res.outcome != LoginOutcome.CONNECTED && res.outcome != LoginOutcome.ALREADY_CONNECTED)
        }
    }

    fun cancelKick() {
        _state.update { it.copy(pendingKick = null) }
        addLog("info", "Diğer cihazın oturumunu sonlandırma iptal edildi.")
    }

    fun endSession() {
        scope.launch {
            notificationDismissedByUser = true
            QuotaNotificationHelper.cancel(appContext)
            val allowInsecure = vault.getSettings().allowInsecureSsl
            _state.update { it.copy(busy = true, busyMessage = "GSB oturumu kapatılıyor…") }
            val (ok, msg) = portalClient.endSession(allowInsecureSsl = allowInsecure)
            val wifi = binder.getWifiInfoState()
            val probe = binder.probeInternet()
            val portal = PortalStatus(reachable = true, authenticated = false)
            val (overall, dnsBlocks, vpnBlocks) = computeOverallStatus(false, wifi, probe, portal)
            _state.update {
                it.copy(
                    overallStatus = overall,
                    busy = false,
                    busyMessage = "",
                    wifi = wifi,
                    internet = probe,
                    portal = portal,
                    dnsBlocksQuota = dnsBlocks,
                    vpnBlocksQuota = vpnBlocks,
                    liveSessionSeconds = 0,
                    autoLogoutAtMs = null,
                    autoLogoutRemainingSec = null,
                )
            }
            autoLogoutJob?.cancel()
            showToast(msg, isError = !ok)
        }
    }

    /**
     * Manual, read-only update check triggered ONLY when the user explicitly taps the button.
     * Sends zero user data and never downloads executable files automatically.
     */
    fun checkForUpdatesManual() {
        if (_state.value.updateCheck.checking) return
        scope.launch {
            _state.update { it.copy(updateCheck = UpdateCheckState(checking = true, message = "GitHub sürümü okunuyor…")) }
            try {
                val client = OkHttpClient.Builder()
                    .connectTimeout(6, TimeUnit.SECONDS)
                    .readTimeout(6, TimeUnit.SECONDS)
                    .build()
                val req = Request.Builder()
                    .url("https://api.github.com/repos/UruxUs/gsb-pulse/releases/latest")
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "GSBPulse-Android/${BuildConfig.VERSION_NAME}")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        _state.update {
                            it.copy(updateCheck = UpdateCheckState(checked = true, message = "Sürüm bilgisi alınamadı (HTTP ${resp.code})."))
                        }
                        return@use
                    }
                    val obj = JSONObject(resp.body?.string().orEmpty())
                    val tag = obj.optString("tag_name", "").trim()
                    val htmlUrl = obj.optString("html_url", "https://github.com/UruxUs/gsb-pulse/releases")
                    val current = BuildConfig.VERSION_NAME.removeSuffix("-debug")
                    val hasNew = isNewerVersion(tag, current)
                    val msg = if (hasNew) {
                        "Yeni sürüm yayınlandı: $tag (Mevcut: v$current)"
                    } else {
                        "Güncelsiniz (v$current • Son sürüm: ${tag.ifBlank { "v$current" }})"
                    }
                    _state.update {
                        it.copy(
                            updateCheck = UpdateCheckState(
                                checked = true,
                                hasUpdate = hasNew,
                                latestVersion = tag,
                                releaseUrl = htmlUrl,
                                message = msg,
                            )
                        )
                    }
                    addLog("info", "Manuel güncelleme kontrolü: $msg")
                }
            } catch (_: Exception) {
                _state.update {
                    it.copy(updateCheck = UpdateCheckState(checked = true, message = "GitHub'a ulaşılamadı. İnternet bağlantınızı kontrol edin."))
                }
            }
        }
    }

    private fun isNewerVersion(remoteTag: String, localVer: String): Boolean {
        val r = remoteTag.trim().removePrefix("v").removePrefix("V").split(".").map { it.toIntOrNull() ?: 0 }
        val l = localVer.trim().removePrefix("v").removePrefix("V").split(".").map { it.toIntOrNull() ?: 0 }
        val n = maxOf(r.size, l.size)
        for (i in 0 until n) {
            val rv = r.getOrElse(i) { 0 }
            val lv = l.getOrElse(i) { 0 }
            if (rv > lv) return true
            if (rv < lv) return false
        }
        return false
    }

    fun dismissRadarNotice() {
        updateSettings { it.copy(radarNoticeDismissed = true) }
    }

    fun scheduleAutoLogout(minutes: Int) {
        autoLogoutJob?.cancel()
        if (minutes <= 0) {
            _state.update { it.copy(autoLogoutAtMs = null, autoLogoutRemainingSec = null) }
            showToast("Otomatik çıkış zamanlayıcısı iptal edildi.")
            return
        }
        val targetMs = System.currentTimeMillis() + minutes * 60_000L
        _state.update { it.copy(autoLogoutAtMs = targetMs, autoLogoutRemainingSec = minutes * 60) }
        addLog("info", "Otomatik çıkış zamanlayıcısı $minutes dakika sonraya kuruldu.")
        showToast("$minutes dakika sonra oturum otomatik kapatılacak.")
        autoLogoutJob = scope.launch {
            while (isActive) {
                val remMs = targetMs - System.currentTimeMillis()
                if (remMs <= 0L) break
                delay(remMs.coerceAtMost(15_000L))
            }
            addLog("info", "Zamanlayıcı doldu, oturum kapatılıyor…")
            endSession()
        }
    }

    fun scanModems() {
        scope.launch {
            _state.update { it.copy(radarScanning = true, radarError = "") }
            val wifi = binder.getWifiInfoState()
            val out = radarScanner.scan(currentBssid = wifi.bssid, triggerActiveScan = true)
            _state.update {
                it.copy(
                    radarScanning = false,
                    radarAps = out.aps,
                    radarError = out.error,
                    wifi = wifi,
                )
            }
            if (out.ok) {
                addLog("info", "Modem taraması tamamlandı: ${out.gsbCount} GSB / ${out.aps.size} toplam modem.")
            } else if (out.error.isNotBlank()) {
                addLog("warn", out.error)
            }
        }
    }

    fun connectToModem(ap: AccessPointItem) {
        scope.launch {
            _state.update { it.copy(busy = true, busyMessage = "${ap.ssid} (${ap.band}) modemine geçiliyor…") }
            val (ok, msg) = radarScanner.connectToBssid(ap.ssid, ap.bssid)
            _state.update { it.copy(busy = false, busyMessage = "") }
            addLog(if (ok) "ok" else "warn", msg)
            showToast(msg, isError = !ok)
            if (ok) {
                delay(1200L)
                refreshNow(quiet = true)
                scanModems()
            }
        }
    }

    fun runSpeedTest() {
        if (_state.value.speedTest.running) return
        scope.launch {
            addLog("info", "Kota dostu hız testi başlatıldı (~1.8 MB).")
            val result = speedTester.run { progress ->
                _state.update { it.copy(speedTest = progress) }
            }
            if (result.error.isNotBlank()) {
                addLog("warn", result.error)
                showToast(result.error, isError = true)
            } else {
                addLog(
                    "ok",
                    "Hız testi: ↓ ${result.downloadMbps ?: "—"} Mbps • ↑ ${result.uploadMbps ?: "—"} Mbps • ${result.pingMs ?: "—"} ms",
                )
            }
        }
    }

    fun addAccount(label: String, tc: String, password: String): String? {
        return try {
            vault.addAccount(label, tc, password, makeActive = true)
            _state.update { it.copy(accounts = vault.listAccountsSafe()) }
            addLog("ok", "Yeni GSB hesabı Android Keystore ile şifrelenerek kaydedildi.")
            showToast("Hesap güvenle kaydedildi.")
            null
        } catch (e: Exception) {
            e.message ?: "Hesap kaydedilemedi."
        }
    }

    fun updateAccount(accountId: String, label: String, tc: String, password: String): String? {
        return try {
            vault.updateAccount(accountId, label, tc, password)
            _state.update { it.copy(accounts = vault.listAccountsSafe()) }
            addLog("ok", "Kayıtlı GSB hesabı güncellendi.")
            showToast("Hesap bilgileri güncellendi.")
            null
        } catch (e: Exception) {
            e.message ?: "Hesap güncellenemedi."
        }
    }

    fun selectAccount(accountId: String) {
        if (vault.setActiveAccount(accountId)) {
            _state.update { it.copy(accounts = vault.listAccountsSafe()) }
            showToast("Aktif hesap değiştirildi.")
        }
    }

    fun deleteAccount(accountId: String) {
        vault.deleteAccount(accountId)
        _state.update { it.copy(accounts = vault.listAccountsSafe()) }
        showToast("Hesap silindi.")
    }

    fun updateSettings(transform: (AppSettings) -> AppSettings) {
        val next = vault.updateSettings(transform)
        _state.update { it.copy(settings = next) }
    }

    fun setTheme(theme: AppTheme) = updateSettings { it.copy(theme = theme) }
    fun setUiMode(mode: UiMode) = updateSettings { it.copy(uiMode = mode) }
    fun setOtherDevicePolicy(policy: OtherDevicePolicy) = updateSettings { it.copy(otherDevicePolicy = policy) }

    /**
     * Builds a strictly sanitized technical diagnostics summary for user-initiated issue reports.
     * Contains ZERO personal/secret data (no TC, password, owner name, IP, MAC, or Wi-Fi name).
     */
    fun buildSanitizedDiagnostics(): String {
        val st = _state.value
        val device = "${Build.MANUFACTURER.trim()} ${Build.MODEL.trim()}".trim()
        val lastErr = st.sslErrorDetail.ifBlank { st.portal.error }.ifBlank { "Yok" }
        return buildString {
            appendLine("Uygulama: GSB Pulse Android v${BuildConfig.VERSION_NAME}")
            appendLine("Cihaz: $device (Android ${Build.VERSION.RELEASE}, API ${Build.VERSION.SDK_INT})")
            appendLine("Durum: ${st.overallStatus.name} | Wi-Fi: ${if (st.wifi.connected) st.wifi.band.ifBlank { "Bağlı" } else "Bağlı Değil"}")
            appendLine("Özel DNS: ${if (st.wifi.privateDnsActive) "Aktif" else "Kapalı"} | Yedek SSL: ${if (st.settings.allowInsecureSsl) "Açık" else "Kapalı (Sıkı)"}")
            append("Son Hata: $lastErr")
        }
    }

    /**
     * Builds a standard GitHub Issues URL that opens in the user's browser ONLY on explicit tap.
     * Sends zero background telemetry.
     */
    fun buildGithubIssueUrl(): String {
        val title = "[Android v${BuildConfig.VERSION_NAME}] Geri Bildirim / Sorun Bildirimi"
        val body = buildString {
            appendLine("### Yaşadığınız Sorun veya Öneri")
            appendLine("(Kısaca açıklayın)")
            appendLine()
            appendLine("### Teknik Bilgi (Şifresiz / Kişisel Veri İçermez)")
            appendLine("```")
            appendLine(buildSanitizedDiagnostics())
            appendLine("```")
        }
        return "https://github.com/UruxUs/gsb-pulse/issues/new?title=${Uri.encode(title)}&body=${Uri.encode(body)}"
    }
}
