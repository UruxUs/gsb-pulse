package com.gsbpulse.android

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Dashboard
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gsbpulse.android.data.UiMode
import com.gsbpulse.android.portal.GsbPortalParser
import com.gsbpulse.android.ui.screens.AccountsScreen
import com.gsbpulse.android.ui.screens.AddAccountDialog
import com.gsbpulse.android.ui.screens.DashboardScreen
import com.gsbpulse.android.ui.screens.KickConfirmDialog
import com.gsbpulse.android.ui.screens.RadarScreen
import com.gsbpulse.android.ui.screens.SettingsScreen
import com.gsbpulse.android.ui.screens.SimpleModeScreen
import com.gsbpulse.android.ui.theme.GsbPulseTheme
import com.gsbpulse.android.ui.theme.LocalPulseColors

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val engine = (application as GsbPulseApp).engine

        setContent {
            val state by engine.state.collectAsStateWithLifecycle()
            GsbPulseTheme(appTheme = state.settings.theme) {
                GsbPulseRoot(
                    engine = engine,
                    onOpenDnsSettings = { openPrivateDnsSettings() },
                    onOpenWifiPanel = { runOnUiThread { openWifiPanel() } },
                    onOpenPortalBrowser = { openUrlInBrowser(GsbPortalParser.LOGIN_PAGE_URL) },
                    onOpenExternalUrl = { url -> openUrlInBrowser(url) },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        (application as GsbPulseApp).engine.onAppResumed()
    }

    private fun openPrivateDnsSettings() {
        val intents = listOf(
            Intent(Settings.ACTION_WIRELESS_SETTINGS),
            Intent(Settings.ACTION_WIFI_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )
        for (i in intents) {
            if (runCatching { startActivity(i) }.isSuccess) return
        }
    }

    private fun openWifiPanel() {
        val intents = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY))
            }
            add(Intent(Settings.ACTION_WIFI_SETTINGS))
            add(Intent(Settings.ACTION_SETTINGS))
        }
        for (i in intents) {
            if (runCatching { startActivity(i) }.isSuccess) return
        }
    }

    private fun openUrlInBrowser(url: String) {
        if (!url.startsWith("https://")) return
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }
    }
}

private data class NavTab(val label: String, val icon: ImageVector)

@Composable
private fun GsbPulseRoot(
    engine: com.gsbpulse.android.engine.PulseEngine,
    onOpenDnsSettings: () -> Unit,
    onOpenWifiPanel: () -> Unit,
    onOpenPortalBrowser: () -> Unit,
    onOpenExternalUrl: (String) -> Unit,
) {
    val c = LocalPulseColors.current
    val context = LocalContext.current
    val state by engine.state.collectAsStateWithLifecycle()

    var selectedTab by remember { mutableIntStateOf(0) }
    var showAddAccount by remember { mutableStateOf(false) }
    var editingAccount by remember { mutableStateOf<com.gsbpulse.android.data.AccountSafe?>(null) }
    val snackbarHostState = remember { SnackbarHostState() }

    fun checkWifiPerm(): Boolean {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        return fine
    }

    var hasLocationPerm by remember { mutableStateOf(checkWifiPerm()) }

    val wifiPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        hasLocationPerm = checkWifiPerm()
        if (hasLocationPerm) engine.scanModems()
    }

    val notifPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        engine.setNotificationQuotaEnabled(granted)
        if (!granted) {
            engine.showToast("Bildirim izni verilmedi — Ayarlar'dan izin verebilirsiniz.", isError = true)
        }
    }

    fun requestWifiPermissions() {
        val perms = buildList {
            add(Manifest.permission.ACCESS_FINE_LOCATION)
            add(Manifest.permission.ACCESS_COARSE_LOCATION)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.NEARBY_WIFI_DEVICES)
            }
        }.toTypedArray()
        wifiPermLauncher.launch(perms)
    }

    fun toggleAutoPilot(enabled: Boolean) {
        engine.setAutoPilotEnabled(enabled)
    }

    fun toggleNotificationQuota(enabled: Boolean) {
        if (enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            engine.setNotificationQuotaEnabled(enabled)
        }
    }

    // Auto-scan when opening Radar tab
    LaunchedEffect(selectedTab) {
        if (selectedTab == 1 && hasLocationPerm && state.radarAps.isEmpty()) {
            engine.scanModems()
        }
    }

    // Toast messages via Snackbar
    LaunchedEffect(state.toast?.id) {
        val msg = state.toast ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg.text)
        engine.dismissToast()
    }

    val tabs = listOf(
        NavTab("Komuta", Icons.Rounded.Dashboard),
        NavTab("Radar", Icons.Rounded.Radar),
        NavTab("Hesaplar", Icons.Rounded.Person),
        NavTab("Ayarlar", Icons.Rounded.Tune),
    )

    Scaffold(
        containerColor = c.bgCanvas,
        snackbarHost = {
            SnackbarHost(snackbarHostState) { data ->
                Snackbar(
                    snackbarData = data,
                    containerColor = c.bgElevated,
                    contentColor = c.text1,
                )
            }
        },
        topBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(c.bgBar)
                    .statusBarsPadding()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(RoundedCornerShape(2.dp))
                                .background(c.olive)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "GSB PULSE",
                            color = c.brass,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.ExtraBold,
                            letterSpacing = 1.2.sp,
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // Quick Sade / Gelişmiş toggle chip
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(c.bgWell)
                                .border(1.dp, c.border, RoundedCornerShape(4.dp))
                                .padding(2.dp)
                        ) {
                            listOf(UiMode.SIMPLE to "Sade", UiMode.ADVANCED to "Gelişmiş").forEach { (m, lbl) ->
                                val act = state.settings.uiMode == m
                                Text(
                                    text = lbl,
                                    color = if (act) c.primaryButtonFg else c.text2,
                                    fontSize = 11.sp,
                                    fontWeight = if (act) FontWeight.Bold else FontWeight.Medium,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(3.dp))
                                        .background(if (act) c.olive else androidx.compose.ui.graphics.Color.Transparent)
                                        .clickable { engine.setUiMode(m) }
                                        .padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                            }
                        }
                        Spacer(Modifier.width(6.dp))
                        IconButton(
                            onClick = { engine.refreshNow(quiet = false) },
                            modifier = Modifier.size(34.dp),
                        ) {
                            Icon(Icons.Rounded.Refresh, contentDescription = "Yenile", tint = c.text1, modifier = Modifier.size(20.dp))
                        }
                    }
                }
                HorizontalDivider(color = c.border)
                if (state.updateCheck.hasUpdate && state.updateCheck.releaseUrl.isNotBlank() && !state.updateBannerDismissed) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(c.oliveSoft)
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(
                                "Yeni Android sürümü: ${state.updateCheck.latestVersion}",
                                color = c.text1,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                "İndirmek için GitHub Releases açılır.",
                                color = c.text2,
                                fontSize = 10.sp,
                            )
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "İndir",
                                color = c.primaryButtonFg,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(c.olive)
                                    .clickable { onOpenExternalUrl(state.updateCheck.releaseUrl) }
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                "×",
                                color = c.text2,
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .clickable { engine.dismissUpdateBanner() }
                                    .padding(horizontal = 4.dp),
                            )
                        }
                    }
                    HorizontalDivider(color = c.border)
                }
            }
        },
        bottomBar = {
            if (state.settings.uiMode == UiMode.ADVANCED) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(c.bgBar)
                        .navigationBarsPadding()
                ) {
                    HorizontalDivider(color = c.border)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 6.dp, horizontal = 8.dp),
                        horizontalArrangement = Arrangement.SpaceAround,
                    ) {
                        tabs.forEachIndexed { index, tab ->
                            val active = selectedTab == index
                            Column(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(5.dp))
                                    .background(if (active) c.oliveSoft else androidx.compose.ui.graphics.Color.Transparent)
                                    .clickable { selectedTab = index }
                                    .padding(horizontal = 14.dp, vertical = 6.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Icon(
                                    tab.icon,
                                    contentDescription = tab.label,
                                    tint = if (active) c.olive else c.text2,
                                    modifier = Modifier.size(20.dp),
                                )
                                Text(
                                    tab.label,
                                    color = if (active) c.olive else c.text2,
                                    fontSize = 10.sp,
                                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                )
                            }
                        }
                    }
                }
            }
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            val openAppSettings: () -> Unit = {
                engine.setUiMode(UiMode.ADVANCED)
                selectedTab = 3
            }
            val enableInsecureSslAndRetry: () -> Unit = {
                engine.updateSettings { it.copy(allowInsecureSsl = true) }
                engine.connectNow()
            }
            val copyDiagnostics: () -> Unit = {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                val text = engine.buildSanitizedDiagnostics()
                cm?.setPrimaryClip(ClipData.newPlainText("GSB Pulse Tanı", text))
                engine.showToast("Şifresiz tanı bilgisi panoya kopyalandı.")
            }

            if (state.settings.uiMode == UiMode.SIMPLE) {
                SimpleModeScreen(
                    state = state,
                    onConnect = { engine.connectNow() },
                    onEndSession = { engine.endSession() },
                    onSelectAccount = { engine.selectAccount(it) },
                    onAddAccountClick = { showAddAccount = true },
                    onPolicyChange = { engine.setOtherDevicePolicy(it) },
                    onAutoPilotToggle = { toggleAutoPilot(it) },
                    onNotificationQuotaToggle = { toggleNotificationQuota(it) },
                    onOpenDnsSettings = onOpenDnsSettings,
                    onOpenPortalBrowser = onOpenPortalBrowser,
                    onOpenAppSettings = openAppSettings,
                    onEnableInsecureSslAndRetry = enableInsecureSslAndRetry,
                    onCopyDiagnostics = copyDiagnostics,
                    onRefresh = { engine.refreshNow(quiet = false) },
                )
            } else {
                when (selectedTab) {
                    0 -> DashboardScreen(
                        state = state,
                        onConnect = { engine.connectNow() },
                        onEndSession = { engine.endSession() },
                        onAutoPilotToggle = { toggleAutoPilot(it) },
                        onNotificationQuotaToggle = { toggleNotificationQuota(it) },
                        onRunSpeedTest = { engine.runSpeedTest() },
                        onScheduleAutoLogout = { engine.scheduleAutoLogout(it) },
                        onOpenDnsSettings = onOpenDnsSettings,
                        onOpenPortalBrowser = onOpenPortalBrowser,
                        onGoToAccounts = { selectedTab = 2 },
                        onOpenAppSettings = openAppSettings,
                        onEnableInsecureSslAndRetry = enableInsecureSslAndRetry,
                        onCopyDiagnostics = copyDiagnostics,
                        onRefresh = { engine.refreshNow(quiet = false) },
                    )
                    1 -> RadarScreen(
                        state = state,
                        hasLocationPermission = hasLocationPerm,
                        onRequestLocationPermission = { requestWifiPermissions() },
                        onScan = { engine.scanModems() },
                        onConnectModem = { engine.connectToModem(it, onOpenWifiPanel = onOpenWifiPanel) },
                        onOpenWifiPanel = onOpenWifiPanel,
                        onDismissRadarNotice = { engine.dismissRadarNotice() },
                    )
                    2 -> AccountsScreen(
                        state = state,
                        onAddClick = { showAddAccount = true },
                        onSelectAccount = { engine.selectAccount(it) },
                        onEditAccount = { editingAccount = it },
                        onDeleteAccount = { engine.deleteAccount(it) },
                    )
                    else -> SettingsScreen(
                        state = state,
                        onUiModeChange = { engine.setUiMode(it) },
                        onThemeChange = { engine.setTheme(it) },
                        onPolicyChange = { engine.setOtherDevicePolicy(it) },
                        onAutoPilotToggle = { toggleAutoPilot(it) },
                        onNotificationQuotaToggle = { toggleNotificationQuota(it) },
                        onPeakHourToggle = { enabled -> engine.updateSettings { it.copy(peakHourMode = enabled) } },
                        onAllowInsecureSslToggle = { enabled ->
                            engine.updateSettings { it.copy(allowInsecureSsl = enabled) }
                            engine.showToast(
                                if (enabled) "Yedek SSL modu açıldı (yalnızca sertifika hatasında kullanın)."
                                else "Sıkı SSL sertifika doğrulaması aktif (önerilen).",
                            )
                        },
                        onAutoCheckUpdatesToggle = { engine.setAutoCheckUpdatesEnabled(it) },
                        onCheckUpdates = { engine.checkForUpdatesManual() },
                        onOpenReleaseUrl = onOpenExternalUrl,
                        onReportIssue = { onOpenExternalUrl(engine.buildGithubIssueUrl()) },
                        onCopyDiagnostics = copyDiagnostics,
                        onOpenDnsSettings = onOpenDnsSettings,
                        onClearLogs = { engine.clearLogs() },
                    )
                }
            }
        }
    }

    state.pendingKick?.let { pending ->
        KickConfirmDialog(
            pending = pending,
            onConfirm = { rememberAuto -> engine.confirmKick(rememberAuto) },
            onDismiss = { engine.cancelKick() },
        )
    }

    if (showAddAccount) {
        AddAccountDialog(
            editingAccount = null,
            onSave = { label, tc, pw -> engine.addAccount(label, tc, pw) },
            onDismiss = { showAddAccount = false },
        )
    }

    editingAccount?.let { acc ->
        AddAccountDialog(
            editingAccount = acc,
            onSave = { label, tc, pw -> engine.updateAccount(acc.id, label, tc, pw) },
            onDismiss = { editingAccount = null },
        )
    }
}
