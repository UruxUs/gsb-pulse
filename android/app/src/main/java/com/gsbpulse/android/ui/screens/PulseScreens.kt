package com.gsbpulse.android.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Dns
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Radar
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gsbpulse.android.data.AccessPointItem
import com.gsbpulse.android.data.AccountSafe
import com.gsbpulse.android.data.AppTheme
import com.gsbpulse.android.data.OtherDevicePolicy
import com.gsbpulse.android.data.OverallStatus
import com.gsbpulse.android.data.PendingKickContext
import com.gsbpulse.android.data.UiMode
import com.gsbpulse.android.data.formatDurationHms
import com.gsbpulse.android.data.formatQuotaGb
import com.gsbpulse.android.engine.PulseUiState
import com.gsbpulse.android.ui.components.LiveSonarRadar
import com.gsbpulse.android.ui.components.QuotaRingGauge
import com.gsbpulse.android.ui.components.SegmentedChoice
import com.gsbpulse.android.ui.components.StatusDot
import com.gsbpulse.android.ui.components.TactileCard
import com.gsbpulse.android.ui.theme.LocalPulseColors
import com.gsbpulse.android.ui.theme.colorsForTheme

data class StatusPresentation(
    val title: String,
    val subtitle: String,
    val accent: Color,
    val buttonLabel: String,
)

@Composable
fun rememberStatusPresentation(st: PulseUiState): StatusPresentation {
    val c = LocalPulseColors.current
    return when (st.overallStatus) {
        OverallStatus.CONNECTED -> StatusPresentation(
            title = "GSB Wi-Fi Oturumu Aktif",
            subtitle = buildString {
                append("İnternet doğrulandı")
                st.internet.latencyMs?.let { append(" • $it ms") }
                if (st.wifi.band.isNotBlank()) append(" • ${st.wifi.band}")
            },
            accent = c.olive,
            buttonLabel = "Bağlantıyı Yeniden Doğrula",
        )
        OverallStatus.CONNECTING -> StatusPresentation(
            title = "Bağlanılıyor…",
            subtitle = st.busyMessage.ifBlank { "GSB portalı ile iletişim kuruluyor…" },
            accent = c.brass,
            buttonLabel = "Bağlanılıyor…",
        )
        OverallStatus.DNS_BLOCKED -> StatusPresentation(
            title = "İnternet Var — Özel DNS Kotayı Gizliyor",
            subtitle = "Özel DNS (${st.wifi.privateDnsServer.ifBlank { "Otomatik" }}) wifi.gsb.gov.tr erişimini engelliyor.",
            accent = c.brass,
            buttonLabel = "Tekrar Dene",
        )
        OverallStatus.PORTAL_LOGIN_NEEDED -> StatusPresentation(
            title = "GSB Portalı Giriş Bekliyor",
            subtitle = buildString {
                if (st.wifi.ssid.isNotBlank()) append("${st.wifi.ssid} bağlı") else append("Wi-Fi bağlı")
                append(" • Tek tıkla oturum açın")
            },
            accent = c.brass,
            buttonLabel = "Tek Tıkla Bağlan",
        )
        OverallStatus.NON_GSB_WIFI -> StatusPresentation(
            title = "Farklı Bir Wi-Fi Ağına Bağlısınız",
            subtitle = "Mevcut ağ: ${st.wifi.ssid.ifBlank { "Bilinmiyor" }} • Yine de GSB girişini deneyebilirsiniz.",
            accent = c.steel,
            buttonLabel = "GSB Girişi Dene",
        )
        OverallStatus.NO_WIFI -> StatusPresentation(
            title = "Wi-Fi Bağlantısı Yok",
            subtitle = "Önce telefonunuzdan GSBWIFI ağına bağlanın (Mobil veriyi kapatmanız gerekmez).",
            accent = c.crimson,
            buttonLabel = "GSB Girişi Dene",
        )
    }
}

// ── SIMPLE MODE SCREEN ──────────────────────────────────────────────────────

@Composable
fun SimpleModeScreen(
    state: PulseUiState,
    onConnect: () -> Unit,
    onEndSession: () -> Unit,
    onSelectAccount: (String) -> Unit,
    onAddAccountClick: () -> Unit,
    onPolicyChange: (OtherDevicePolicy) -> Unit,
    onAutoPilotToggle: (Boolean) -> Unit,
    onNotificationQuotaToggle: (Boolean) -> Unit,
    onOpenDnsSettings: () -> Unit,
    onOpenPortalBrowser: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onEnableInsecureSslAndRetry: () -> Unit,
    onCopyDiagnostics: () -> Unit,
    onRefresh: () -> Unit,
) {
    val c = LocalPulseColors.current
    val pres = rememberStatusPresentation(state)
    val primary = state.portal.primaryPackage

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Hero Card
        item {
            TactileCard(accentBarColor = pres.accent, borderColor = pres.accent.copy(alpha = 0.55f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusDot(pres.accent, 11.dp)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(pres.title, color = c.text1, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(2.dp))
                        Text(pres.subtitle, color = c.text2, fontSize = 12.sp)
                    }
                }

                if (primary != null) {
                    Spacer(Modifier.height(14.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(5.dp))
                            .background(c.bgWell)
                            .border(1.dp, c.border, RoundedCornerShape(5.dp))
                            .padding(12.dp)
                    ) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Kalan Genel Kota", color = c.text2, fontSize = 12.sp)
                            Text(
                                "${formatQuotaGb(primary.remainingMb)} / ${formatQuotaGb(primary.totalMb)} (${primary.percentRemaining.toInt()}%)",
                                color = c.text1,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                        LinearProgressIndicator(
                            progress = { (primary.percentRemaining / 100.0).toFloat().coerceIn(0f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(8.dp)
                                .clip(RoundedCornerShape(4.dp)),
                            color = c.olive,
                            trackColor = c.border,
                        )
                        Spacer(Modifier.height(6.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(
                                "Süre: ${primary.remainingTime.ifBlank { "—" }}",
                                color = c.text3,
                                fontSize = 11.sp,
                            )
                            primary.dailyBudgetMb?.let {
                                Text(
                                    "Günlük: ~${formatQuotaGb(it)}",
                                    color = c.brass,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(14.dp))
                Button(
                    onClick = onConnect,
                    enabled = !state.busy,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                    shape = RoundedCornerShape(5.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = c.olive,
                        contentColor = c.primaryButtonFg,
                    ),
                ) {
                    if (state.busy) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = c.primaryButtonFg,
                        )
                        Spacer(Modifier.width(10.dp))
                    }
                    Text(pres.buttonLabel, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                }

                if (state.portal.authenticated) {
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = onEndSession,
                        enabled = !state.busy,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(42.dp),
                        shape = RoundedCornerShape(5.dp),
                        border = BorderStroke(1.dp, c.crimson.copy(alpha = 0.6f)),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = c.crimson),
                    ) {
                        Text("Oturumu Kapat", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        if (state.yieldedToOtherDevice) {
            item {
                YieldedNoticeCard(
                    message = state.yieldMessage,
                    onTakeOver = onConnect,
                )
            }
        }

        if (state.sslErrorActive) {
            item {
                SslErrorNoticeCard(
                    errorDetail = state.sslErrorDetail,
                    onOpenAppSettings = onOpenAppSettings,
                    onEnableInsecureSslAndRetry = onEnableInsecureSslAndRetry,
                    onCopyDiagnostics = onCopyDiagnostics,
                )
            }
        }

        if (state.dnsBlocksQuota) {
            item {
                DnsHintCard(
                    serverName = state.wifi.privateDnsServer,
                    onOpenSettings = onOpenDnsSettings,
                )
            }
        }

        if (state.vpnBlocksQuota) {
            item {
                VpnQuotaHintCard(onRefresh = onRefresh)
            }
        }

        if (!state.portal.authenticated && !state.dnsBlocksQuota && !state.vpnBlocksQuota &&
            !state.sslErrorActive && state.wifi.connected && state.portal.error.isNotBlank()
        ) {
            item {
                PortalErrorHintCard(errorText = state.portal.error, onRefresh = onRefresh)
            }
        }

        if (state.captchaNeeded) {
            item {
                CaptchaAlertCard(onOpenBrowser = onOpenPortalBrowser)
            }
        }

        if (state.surveyNeeded) {
            item {
                SurveyAlertCard(onOpenBrowser = onOpenPortalBrowser)
            }
        }

        state.portal.socialPackage?.takeIf { it.totalMb > 0.0 && it.remainingMb <= 250.0 }?.let { soc ->
            item {
                SocialQuotaNoticeCard(remainingMb = soc.remainingMb)
            }
        }

        // Quick Controls Card
        item {
            TactileCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column {
                        Text("Aktif Hesap", color = c.text1, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                        Text("Android Keystore ile şifreli", color = c.text3, fontSize = 11.sp)
                    }
                    OutlinedButton(
                        onClick = onAddAccountClick,
                        shape = RoundedCornerShape(4.dp),
                        border = BorderStroke(1.dp, c.borderStrong),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Icon(Icons.Rounded.Add, contentDescription = null, modifier = Modifier.size(16.dp), tint = c.text1)
                        Spacer(Modifier.width(4.dp))
                        Text("Ekle", color = c.text1, fontSize = 12.sp)
                    }
                }
                Spacer(Modifier.height(10.dp))
                if (state.accounts.isEmpty()) {
                    Text(
                        "Henüz hesap eklenmedi. Yukarıdan GSB hesabınızı ekleyin.",
                        color = c.brass,
                        fontSize = 12.sp,
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (acc in state.accounts) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(4.dp))
                                    .background(if (acc.isActive) c.oliveSoft else c.bgWell)
                                    .border(
                                        1.dp,
                                        if (acc.isActive) c.olive else c.border,
                                        RoundedCornerShape(4.dp),
                                    )
                                    .clickable { onSelectAccount(acc.id) }
                                    .padding(horizontal = 12.dp, vertical = 9.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    "${acc.label} (${acc.tcMasked})",
                                    color = c.text1,
                                    fontSize = 13.sp,
                                    fontWeight = if (acc.isActive) FontWeight.Bold else FontWeight.Normal,
                                )
                                if (acc.isActive) {
                                    Icon(Icons.Rounded.CheckCircle, null, tint = c.olive, modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(14.dp))
                HorizontalDivider(color = c.border)
                Spacer(Modifier.height(14.dp))

                Text("Başka cihaz bağlıysa", color = c.text1, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Text("Bilgisayar veya başka cihaz açıksa ne yapılsın?", color = c.text2, fontSize = 11.sp)
                Spacer(Modifier.height(8.dp))
                SegmentedChoice(
                    options = listOf(
                        OtherDevicePolicy.ASK to "Bana Sor",
                        OtherDevicePolicy.AUTO to "Otomatik At",
                        OtherDevicePolicy.NEVER to "Dokunma",
                    ),
                    selected = state.settings.otherDevicePolicy,
                    onSelect = onPolicyChange,
                )

                Spacer(Modifier.height(14.dp))
                HorizontalDivider(color = c.border)
                Spacer(Modifier.height(10.dp))

                SettingSwitchRow(
                    title = "Otomatik Yeniden Bağlan (Auto-Pilot)",
                    subtitle = "GSB ağına geçince veya bağlantı kopunca arka planda otomatik giriş yapar.",
                    checked = state.settings.autoPilot,
                    onCheckedChange = onAutoPilotToggle,
                )
                Spacer(Modifier.height(10.dp))
                HorizontalDivider(color = c.border)
                Spacer(Modifier.height(10.dp))
                SettingSwitchRow(
                    title = "Canlı Kota Bildirimi",
                    subtitle = "Yalnızca GSB ağına bağlıyken görünür; kaydırarak istediğiniz an silebilirsiniz.",
                    checked = state.settings.showNotificationQuota,
                    onCheckedChange = onNotificationQuotaToggle,
                )
            }
        }
    }
}

// ── ADVANCED TAB 1: DASHBOARD ───────────────────────────────────────────────

@Composable
fun DashboardScreen(
    state: PulseUiState,
    onConnect: () -> Unit,
    onEndSession: () -> Unit,
    onAutoPilotToggle: (Boolean) -> Unit,
    onNotificationQuotaToggle: (Boolean) -> Unit,
    onRunSpeedTest: () -> Unit,
    onScheduleAutoLogout: (Int) -> Unit,
    onOpenDnsSettings: () -> Unit,
    onOpenPortalBrowser: () -> Unit,
    onGoToAccounts: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onEnableInsecureSslAndRetry: () -> Unit,
    onCopyDiagnostics: () -> Unit,
    onRefresh: () -> Unit,
) {
    val c = LocalPulseColors.current
    val pres = rememberStatusPresentation(state)
    val primary = state.portal.primaryPackage
    val social = state.portal.socialPackage

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (state.accounts.isEmpty()) {
            item {
                TactileCard(accentBarColor = c.brass, borderColor = c.brass) {
                    Text("Hesap Eklenmedi", color = c.brass, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(4.dp))
                    Text("Tek tıkla GSB Wi-Fi girişi için önce hesabınızı Android Keystore kasasına kaydedin.", color = c.text2, fontSize = 12.sp)
                    Spacer(Modifier.height(10.dp))
                    Button(
                        onClick = onGoToAccounts,
                        shape = RoundedCornerShape(4.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = c.brass, contentColor = c.primaryButtonFg),
                    ) {
                        Text("Hesap Ekle", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // Hero Status Card
        item {
            TactileCard(accentBarColor = pres.accent, borderColor = pres.accent.copy(alpha = 0.5f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    StatusDot(pres.accent, 11.dp)
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(pres.title, color = c.text1, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                        Text(pres.subtitle, color = c.text2, fontSize = 12.sp)
                    }
                }

                Spacer(Modifier.height(12.dp))
                // 3 telemetry tiles
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    TelemetryMiniBox(
                        label = "OTURUM SÜRESİ",
                        value = if (state.portal.authenticated) formatDurationHms(state.liveSessionSeconds) else "—",
                        modifier = Modifier.weight(1f),
                    )
                    TelemetryMiniBox(
                        label = "SİNYAL",
                        value = if (state.wifi.connected) "%${state.wifi.signalPercent} ${state.wifi.band}" else "Yok",
                        modifier = Modifier.weight(1f),
                    )
                    TelemetryMiniBox(
                        label = "GECİKME",
                        value = state.internet.latencyMs?.let { "$it ms" } ?: "—",
                        modifier = Modifier.weight(1f),
                    )
                }

                if (state.portal.ownerName.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Kullanıcı: ${state.portal.ownerName}" +
                            if (state.portal.loginTime.isNotBlank()) " • Giriş: ${state.portal.loginTime}" else "",
                        color = c.text3,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                Spacer(Modifier.height(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = onConnect,
                        enabled = !state.busy,
                        modifier = Modifier
                            .weight(1f)
                            .height(44.dp),
                        shape = RoundedCornerShape(5.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = c.olive, contentColor = c.primaryButtonFg),
                    ) {
                        if (state.busy) {
                            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = c.primaryButtonFg)
                            Spacer(Modifier.width(8.dp))
                        }
                        Text(pres.buttonLabel, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    }
                    if (state.portal.authenticated) {
                        OutlinedButton(
                            onClick = onEndSession,
                            enabled = !state.busy,
                            modifier = Modifier.height(44.dp),
                            shape = RoundedCornerShape(5.dp),
                            border = BorderStroke(1.dp, c.crimson.copy(alpha = 0.65f)),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = c.crimson),
                        ) {
                            Icon(Icons.Rounded.PowerSettingsNew, null, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        }

        if (state.yieldedToOtherDevice) {
            item { YieldedNoticeCard(state.yieldMessage, onConnect) }
        }
        if (state.sslErrorActive) {
            item {
                SslErrorNoticeCard(
                    errorDetail = state.sslErrorDetail,
                    onOpenAppSettings = onOpenAppSettings,
                    onEnableInsecureSslAndRetry = onEnableInsecureSslAndRetry,
                    onCopyDiagnostics = onCopyDiagnostics,
                )
            }
        }
        if (state.dnsBlocksQuota) {
            item { DnsHintCard(state.wifi.privateDnsServer, onOpenDnsSettings) }
        }
        if (state.vpnBlocksQuota) {
            item { VpnQuotaHintCard(onRefresh = onRefresh) }
        }
        if (!state.portal.authenticated && !state.dnsBlocksQuota && !state.vpnBlocksQuota &&
            !state.sslErrorActive && state.wifi.connected && state.portal.error.isNotBlank()
        ) {
            item { PortalErrorHintCard(errorText = state.portal.error, onRefresh = onRefresh) }
        }
        if (state.captchaNeeded) {
            item { CaptchaAlertCard(onOpenPortalBrowser) }
        }
        if (state.surveyNeeded) {
            item { SurveyAlertCard(onOpenPortalBrowser) }
        }
        social?.takeIf { it.totalMb > 0.0 && it.remainingMb <= 250.0 }?.let { soc ->
            item { SocialQuotaNoticeCard(remainingMb = soc.remainingMb) }
        }

        // Dual Quota Ring Gauges
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                QuotaRingGauge(
                    title = "Genel Kota",
                    valueText = primary?.let { String.format(java.util.Locale.US, "%.1f", it.remainingMb / 1024.0) } ?: "—",
                    unitLabel = "GB KALAN",
                    subText = primary?.dailyBudgetMb?.let { "~${formatQuotaGb(it)} / gün" }
                        ?: primary?.let { "Toplam ${formatQuotaGb(it.totalMb)}" }
                        ?: "Portal bekleniyor",
                    percentRemaining = primary?.percentRemaining?.toFloat() ?: 0f,
                    accentColor = c.olive,
                    modifier = Modifier.weight(1f),
                )
                QuotaRingGauge(
                    title = "Sosyal Medya",
                    valueText = social?.let { String.format(java.util.Locale.US, "%.2f", it.remainingMb / 1024.0) } ?: "—",
                    unitLabel = "GB KALAN",
                    subText = social?.let { "Toplam ${formatQuotaGb(it.totalMb)}" } ?: "Paket bilgisi yok",
                    percentRemaining = social?.percentRemaining?.toFloat() ?: 0f,
                    accentColor = c.steel,
                    modifier = Modifier.weight(1f),
                )
            }
        }

        // Quick First-Screen Controls: Auto-Pilot & Dismissable GSB-Only Quota Notification
        item {
            TactileCard {
                SettingSwitchRow(
                    title = "Canlı Kota Bildirimi",
                    subtitle = "Yalnızca GSB ağına bağlıyken görünür; kaydırarak kolayca silinebilir.",
                    checked = state.settings.showNotificationQuota,
                    onCheckedChange = onNotificationQuotaToggle,
                )
                Spacer(Modifier.height(8.dp))
                HorizontalDivider(color = c.border)
                Spacer(Modifier.height(8.dp))
                SettingSwitchRow(
                    title = "Auto-Pilot (Otomatik Yeniden Bağlan)",
                    subtitle = "GSB Wi-Fi'ye geçince veya oturum düşünce başka cihazı atmadan yeniden bağlanır.",
                    checked = state.settings.autoPilot,
                    onCheckedChange = onAutoPilotToggle,
                )
            }
        }

        // Quota-Friendly Speed Test Card
        item {
            val st = state.speedTest
            TactileCard(accentBarColor = c.brass) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Speed, null, tint = c.brass, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Text("Kota Dostu Hız Testi", color = c.text1, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                            Text(
                                st.stage.ifBlank { "Sadece ~1.8 MB kullanır" },
                                color = c.text2,
                                fontSize = 11.sp,
                            )
                        }
                    }
                    Button(
                        onClick = onRunSpeedTest,
                        enabled = !st.running,
                        shape = RoundedCornerShape(4.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = c.olive, contentColor = c.primaryButtonFg),
                    ) {
                        Text(if (st.running) "Ölçülüyor…" else "Test Et", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
                Spacer(Modifier.height(12.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TelemetryMiniBox(
                        label = "↓ İNDİRME",
                        value = st.downloadMbps?.let { "$it Mbps" } ?: "—",
                        valueColor = c.olive,
                        modifier = Modifier.weight(1f),
                    )
                    TelemetryMiniBox(
                        label = "↑ YÜKLEME",
                        value = st.uploadMbps?.let { "$it Mbps" } ?: "—",
                        valueColor = c.steel,
                        modifier = Modifier.weight(1f),
                    )
                    TelemetryMiniBox(
                        label = "PİNG",
                        value = st.pingMs?.let { "$it ms" } ?: "—",
                        valueColor = c.brass,
                        modifier = Modifier.weight(1f),
                    )
                }
                if (st.error.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(st.error, color = c.crimson, fontSize = 11.sp)
                }
            }
        }

        // Auto-Logout Timer Card
        item {
            TactileCard {
                Text("Otomatik Çıkış Zamanlayıcısı", color = c.text1, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Text(
                    if (state.autoLogoutAtMs != null) {
                        val rem = state.autoLogoutRemainingSec
                        if (rem != null) "Zamanlayıcı aktif — Kalan: ${formatDurationHms(rem)}"
                        else "Zamanlayıcı aktif — süre dolunca oturum kapanacak."
                    } else {
                        "Uyurken ya da bilgisayara geçerken oturumu otomatik kapatın."
                    },
                    color = if (state.autoLogoutAtMs != null) c.brass else c.text2,
                    fontSize = 11.sp,
                )
                Spacer(Modifier.height(10.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(30 to "30 dk", 60 to "1 sa", 120 to "2 sa", 0 to "İptal").forEach { (mins, lbl) ->
                        OutlinedButton(
                            onClick = { onScheduleAutoLogout(mins) },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(4.dp),
                            border = BorderStroke(1.dp, if (mins == 0 && state.autoLogoutAtMs != null) c.crimson else c.borderStrong),
                            contentPadding = PaddingValues(vertical = 6.dp),
                        ) {
                            Text(lbl, color = if (mins == 0 && state.autoLogoutAtMs != null) c.crimson else c.text1, fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }
}

// ── ADVANCED TAB 2: 5 GHZ MODEM RADAR ───────────────────────────────────────

@Composable
fun RadarScreen(
    state: PulseUiState,
    hasLocationPermission: Boolean,
    onRequestLocationPermission: () -> Unit,
    onScan: () -> Unit,
    onConnectModem: (AccessPointItem) -> Unit,
    onOpenWifiPanel: () -> Unit,
    onDismissRadarNotice: () -> Unit,
) {
    val c = LocalPulseColors.current
    var selectedBssid by remember { mutableStateOf<String?>(null) }
    var gsbOnly by remember { mutableStateOf(true) }
    var showRadarPopup by remember(state.settings.radarNoticeDismissed) {
        mutableStateOf(!state.settings.radarNoticeDismissed)
    }

    val filtered = remember(state.radarAps, gsbOnly) {
        if (gsbOnly) state.radarAps.filter { it.isGsb } else state.radarAps
    }

    if (showRadarPopup) {
        var dontShowAgain by remember { mutableStateOf(true) }
        AlertDialog(
            onDismissRequest = {
                if (dontShowAgain) onDismissRadarNotice()
                showRadarPopup = false
            },
            containerColor = c.bgPanel,
            titleContentColor = c.text1,
            textContentColor = c.text2,
            title = { Text("Mobil Modem Radarı Hakkında", fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    Text(
                        "Android cihazların Wi-Fi ve sinyal yönetimi kısıtları nedeniyle 5 GHz / BSSID kilidi her telefon ve konumda verimli çalışmayabilir; sinyal zayıfladığında telefon otomatik olarak 2.4 GHz modeme dönebilir.",
                        fontSize = 13.sp,
                    )
                    Spacer(Modifier.height(10.dp))
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.clickable { dontShowAgain = !dontShowAgain },
                    ) {
                        Checkbox(
                            checked = dontShowAgain,
                            onCheckedChange = { dontShowAgain = it },
                            colors = CheckboxDefaults.colors(checkedColor = c.olive),
                        )
                        Text("Bir daha gösterme", color = c.text1, fontSize = 12.sp)
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (dontShowAgain) onDismissRadarNotice()
                        showRadarPopup = false
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = c.olive, contentColor = c.primaryButtonFg),
                ) {
                    Text("Anladım", fontWeight = FontWeight.Bold)
                }
            },
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Permanent thin informational notice strip at top of Radar screen
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(4.dp))
                    .background(c.brassSoft)
                    .border(1.dp, c.brass.copy(alpha = 0.45f), RoundedCornerShape(4.dp))
                    .padding(horizontal = 10.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.WarningAmber, null, tint = c.brass, modifier = Modifier.size(15.dp))
                Spacer(Modifier.width(7.dp))
                Text(
                    "Bu özellik Android cihazlarda Wi-Fi ve sinyal kısıtları nedeniyle her zaman verimli çalışmayabilir.",
                    color = c.text1,
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                )
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f).padding(end = 8.dp)) {
                    Text("Modem Radarı", color = c.text1, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    Text("GSB modemini seçin veya diğer ağlar için Wi-Fi ayarını açın", color = c.text2, fontSize = 11.sp)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedButton(
                        onClick = onOpenWifiPanel,
                        shape = RoundedCornerShape(4.dp),
                        border = BorderStroke(1.dp, c.borderStrong),
                        contentPadding = PaddingValues(horizontal = 9.dp, vertical = 8.dp),
                    ) {
                        Text("Wi-Fi Ayarı", color = c.text1, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                    }
                    Button(
                        onClick = if (hasLocationPermission) onScan else onRequestLocationPermission,
                        enabled = !state.radarScanning,
                        shape = RoundedCornerShape(4.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = c.olive, contentColor = c.primaryButtonFg),
                        contentPadding = PaddingValues(horizontal = 11.dp, vertical = 8.dp),
                    ) {
                        Icon(Icons.Rounded.Radar, null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(5.dp))
                        Text(if (state.radarScanning) "Taranıyor…" else "Tara", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        if (!hasLocationPermission) {
            item {
                TactileCard(accentBarColor = c.brass, borderColor = c.brass) {
                    Text("Konum / Yakındaki Wi-Fi İzni Gerekli", color = c.brass, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Android, çevredeki 5 GHz / 2.4 GHz Wi-Fi modemlerini listeleyebilmek için Konum izni ister. Konumunuz hiçbir yere gönderilmez.",
                        color = c.text2,
                        fontSize = 12.sp,
                    )
                    Spacer(Modifier.height(10.dp))
                    Button(
                        onClick = onRequestLocationPermission,
                        shape = RoundedCornerShape(4.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = c.brass, contentColor = c.primaryButtonFg),
                    ) {
                        Text("İzin Ver ve Tara", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        item {
            LiveSonarRadar(
                aps = filtered,
                selectedBssid = selectedBssid,
                onSelectAp = { selectedBssid = it.bssid },
            )
        }

        item {
            SegmentedChoice(
                options = listOf(true to "Sadece GSB Ağları", false to "Tüm Ağlar (${state.radarAps.size})"),
                selected = gsbOnly,
                onSelect = { gsbOnly = it },
            )
        }

        if (state.radarError.isNotBlank()) {
            item {
                TactileCard(accentBarColor = c.crimson) {
                    Text(state.radarError, color = c.crimson, fontSize = 12.sp)
                }
            }
        }

        if (filtered.isEmpty() && !state.radarScanning) {
            item {
                TactileCard {
                    Text(
                        "Görünür modem bulunamadı. 'Tara' düğmesine dokunarak çevreyi tarayın.",
                        color = c.text2,
                        fontSize = 12.sp,
                    )
                }
            }
        }

        items(filtered, key = { it.bssid }) { ap ->
            val isSel = ap.bssid == selectedBssid
            TactileCard(
                accentBarColor = when {
                    ap.isCurrent -> c.olive
                    ap.recommended -> c.brass
                    ap.is5Ghz -> c.steel
                    else -> c.borderStrong
                },
                borderColor = if (isSel) c.brass else null,
                modifier = Modifier.clickable { selectedBssid = ap.bssid },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(ap.ssid, color = c.text1, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.width(6.dp))
                            Text(
                                ap.band,
                                color = if (ap.is5Ghz) c.olive else c.text2,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(3.dp))
                                    .background(if (ap.is5Ghz) c.oliveSoft else c.bgWell)
                                    .padding(horizontal = 5.dp, vertical = 2.dp),
                            )
                            if (ap.recommended) {
                                Spacer(Modifier.width(5.dp))
                                Text(
                                    "EN İYİ",
                                    color = c.brass,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(3.dp))
                                        .background(c.brassSoft)
                                        .padding(horizontal = 5.dp, vertical = 2.dp),
                                )
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "Sinyal %${ap.signalPercent} (${ap.rssiDbm} dBm) • Kanal ${ap.channel} • ${ap.standard}",
                            color = c.text2,
                            fontSize = 11.sp,
                        )
                        Text(
                            "${ap.bssid} • Skor ${ap.score}/99",
                            color = c.text3,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                    Spacer(Modifier.width(8.dp))
                    if (ap.isCurrent) {
                        Text(
                            "BAĞLI",
                            color = c.olive,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                        )
                    } else {
                        OutlinedButton(
                            onClick = { onConnectModem(ap) },
                            enabled = !state.busy,
                            shape = RoundedCornerShape(4.dp),
                            border = BorderStroke(1.dp, if (ap.recommended) c.brass else c.borderStrong),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Text("Geç", color = c.text1, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }
}

// ── ADVANCED TAB 3: ACCOUNTS ────────────────────────────────────────────────

@Composable
fun AccountsScreen(
    state: PulseUiState,
    onAddClick: () -> Unit,
    onSelectAccount: (String) -> Unit,
    onEditAccount: (AccountSafe) -> Unit,
    onDeleteAccount: (String) -> Unit,
) {
    val c = LocalPulseColors.current

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("GSB Hesapları", color = c.text1, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Lock, null, tint = c.olive, modifier = Modifier.size(13.dp))
                        Spacer(Modifier.width(4.dp))
                        Text(
                            if (state.isHardwareEncrypted) "Android Keystore AES-256 Şifreli Kasa"
                            else "Yerel Özel Depolama",
                            color = c.text2,
                            fontSize = 11.sp,
                        )
                    }
                }
                Button(
                    onClick = onAddClick,
                    shape = RoundedCornerShape(4.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = c.olive, contentColor = c.primaryButtonFg),
                ) {
                    Icon(Icons.Rounded.Add, null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Hesap Ekle", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                }
            }
        }

        if (state.accounts.isEmpty()) {
            item {
                TactileCard {
                    Text("Henüz GSB hesabı eklenmedi.", color = c.text1, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Bilgileriniz yalnızca bu telefonda donanım anahtarıyla şifrelenerek saklanır; hiçbir sunucuya gönderilmez.",
                        color = c.text2,
                        fontSize = 12.sp,
                    )
                }
            }
        }

        items(state.accounts, key = { it.id }) { acc ->
            TactileCard(
                accentBarColor = if (acc.isActive) c.olive else c.borderStrong,
                modifier = Modifier.clickable { onSelectAccount(acc.id) },
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(acc.label, color = c.text1, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                            if (acc.isActive) {
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    "AKTİF",
                                    color = c.olive,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.ExtraBold,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(3.dp))
                                        .background(c.oliveSoft)
                                        .padding(horizontal = 5.dp, vertical = 2.dp),
                                )
                            }
                        }
                        Spacer(Modifier.height(3.dp))
                        Text(acc.tcMasked, color = c.text2, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                        if (acc.lastRemainingMb != null) {
                            Text(
                                "Son bilinen kota: ${formatQuotaGb(acc.lastRemainingMb)} / ${formatQuotaGb(acc.lastTotalMb)}",
                                color = c.text3,
                                fontSize = 11.sp,
                            )
                        }
                    }
                    Row {
                        IconButton(onClick = { onEditAccount(acc) }) {
                            Icon(Icons.Rounded.Edit, contentDescription = "Düzenle", tint = c.text2)
                        }
                        IconButton(onClick = { onDeleteAccount(acc.id) }) {
                            Icon(Icons.Rounded.DeleteOutline, contentDescription = "Sil", tint = c.crimson)
                        }
                    }
                }
            }
        }
    }
}

// ── ADVANCED TAB 4: SETTINGS & LOGS ─────────────────────────────────────────

@Composable
fun SettingsScreen(
    state: PulseUiState,
    onUiModeChange: (UiMode) -> Unit,
    onThemeChange: (AppTheme) -> Unit,
    onPolicyChange: (OtherDevicePolicy) -> Unit,
    onAutoPilotToggle: (Boolean) -> Unit,
    onNotificationQuotaToggle: (Boolean) -> Unit,
    onPeakHourToggle: (Boolean) -> Unit,
    onAllowInsecureSslToggle: (Boolean) -> Unit,
    onAutoCheckUpdatesToggle: (Boolean) -> Unit,
    onCheckUpdates: () -> Unit,
    onOpenReleaseUrl: (String) -> Unit,
    onReportIssue: () -> Unit,
    onCopyDiagnostics: () -> Unit,
    onOpenDnsSettings: () -> Unit,
    onClearLogs: () -> Unit,
) {
    val c = LocalPulseColors.current

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Appearance & Mode
        item {
            TactileCard {
                Text("Arayüz Modu", color = c.text1, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                SegmentedChoice(
                    options = listOf(UiMode.SIMPLE to "Sade Mod", UiMode.ADVANCED to "Gelişmiş Mod"),
                    selected = state.settings.uiMode,
                    onSelect = onUiModeChange,
                )

                Spacer(Modifier.height(14.dp))
                Text("Tema", color = c.text1, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppTheme.entries.chunked(2).forEach { pair ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            pair.forEach { th ->
                                val pal = colorsForTheme(th)
                                val active = state.settings.theme == th
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(5.dp))
                                        .background(pal.bgPanel)
                                        .border(
                                            if (active) 2.dp else 1.dp,
                                            if (active) c.brass else pal.border,
                                            RoundedCornerShape(5.dp),
                                        )
                                        .clickable { onThemeChange(th) }
                                        .padding(10.dp),
                                ) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                        Box(Modifier.size(16.dp, 6.dp).background(pal.olive))
                                        Box(Modifier.size(16.dp, 6.dp).background(pal.brass))
                                    }
                                    Spacer(Modifier.height(6.dp))
                                    Text(th.label, color = pal.text1, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                }
            }
        }

        // Connection Behavior
        item {
            TactileCard {
                Text("Başka Cihaz Bağlıysa", color = c.text1, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(8.dp))
                SegmentedChoice(
                    options = listOf(
                        OtherDevicePolicy.ASK to "Bana Sor",
                        OtherDevicePolicy.AUTO to "Otomatik At",
                        OtherDevicePolicy.NEVER to "Dokunma",
                    ),
                    selected = state.settings.otherDevicePolicy,
                    onSelect = onPolicyChange,
                )

                Spacer(Modifier.height(14.dp))
                HorizontalDivider(color = c.border)
                Spacer(Modifier.height(10.dp))

                SettingSwitchRow(
                    title = "Auto-Pilot (Otomatik Bağlan & Kopunca Yenile)",
                    subtitle = "GSB Wi-Fi'ye bağlanınca veya oturum düşünce başka cihazı atmadan otomatik giriş yapar.",
                    checked = state.settings.autoPilot,
                    onCheckedChange = onAutoPilotToggle,
                )
                Spacer(Modifier.height(8.dp))
                SettingSwitchRow(
                    title = "Bildirim Çubuğunda Canlı Kota",
                    subtitle = "Yalnızca GSB ağına bağlıyken görünür; ağdan çıkınca otomatik gider ve her zaman kaydırılarak silinebilir.",
                    checked = state.settings.showNotificationQuota,
                    onCheckedChange = onNotificationQuotaToggle,
                )
                Spacer(Modifier.height(8.dp))
                SettingSwitchRow(
                    title = "Yoğun Saat Optimizasyonu",
                    subtitle = "Akşam saatlerinde çift kapı yarışı ve akıllı yeniden deneme kullanır.",
                    checked = state.settings.peakHourMode,
                    onCheckedChange = onPeakHourToggle,
                )
                Spacer(Modifier.height(10.dp))
                HorizontalDivider(color = c.border)
                Spacer(Modifier.height(10.dp))

                SettingSwitchRow(
                    title = "SSL Sertifika Hatasında Yedek Mod (Riskli)",
                    subtitle = "Varsayılan kapalıdır ve güvenli olan budur. Hız kazandırmaz; yalnızca GSB portalı sertifika hatası verirse geçici açın. Açıkken sahte Wi-Fi (MITM) koruması zayıflar.",
                    checked = state.settings.allowInsecureSsl,
                    onCheckedChange = onAllowInsecureSslToggle,
                )
                Spacer(Modifier.height(10.dp))
                HorizontalDivider(color = c.border)
                Spacer(Modifier.height(10.dp))

                SettingSwitchRow(
                    title = "Açılışta Güncelleme Kontrol Et",
                    subtitle = "Açılışta yalnızca salt-okunur sürüm dosyasını okur; veri göndermez, dosya indirmez.",
                    checked = state.settings.autoCheckUpdates,
                    onCheckedChange = onAutoCheckUpdatesToggle,
                )
                Spacer(Modifier.height(10.dp))
                HorizontalDivider(color = c.border)
                Spacer(Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f).padding(end = 10.dp)) {
                        Text("Güncelleme Kontrolü", color = c.text1, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        Text(
                            state.updateCheck.message.ifBlank {
                                "Android sürümünü salt-okunur kontrol eder; veri göndermez, dosya indirmez."
                            },
                            color = if (state.updateCheck.hasUpdate) c.olive else c.text2,
                            fontSize = 11.sp,
                        )
                    }
                    OutlinedButton(
                        onClick = onCheckUpdates,
                        enabled = !state.updateCheck.checking,
                        shape = RoundedCornerShape(4.dp),
                        border = BorderStroke(1.dp, c.borderStrong),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Text(
                            if (state.updateCheck.checking) "Bakılıyor…" else "Kontrol Et",
                            color = c.text1,
                            fontSize = 12.sp,
                        )
                    }
                }
                if (state.updateCheck.hasUpdate && state.updateCheck.releaseUrl.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Button(
                        onClick = { onOpenReleaseUrl(state.updateCheck.releaseUrl) },
                        shape = RoundedCornerShape(4.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = c.olive, contentColor = c.primaryButtonFg),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) {
                        Text("GitHub'da Yeni Sürümü Gör (${state.updateCheck.latestVersion})", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
                Spacer(Modifier.height(10.dp))
                HorizontalDivider(color = c.border)
                Spacer(Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Android Özel DNS Ayarı", color = c.text1, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        Text(
                            if (state.wifi.privateDnsActive) "Aktif (${state.wifi.privateDnsServer.ifBlank { "Otomatik" }}) — Kotayı gizleyebilir."
                            else "Kapalı — Portal ve kota erişimi açık.",
                            color = if (state.wifi.privateDnsActive) c.brass else c.text2,
                            fontSize = 11.sp,
                        )
                    }
                    OutlinedButton(
                        onClick = onOpenDnsSettings,
                        shape = RoundedCornerShape(4.dp),
                        border = BorderStroke(1.dp, c.borderStrong),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Text("Ayarları Aç", color = c.text1, fontSize = 12.sp)
                    }
                }
            }
        }

        // Zero-Risk Developer Feedback & Sanitized Diagnostics
        item {
            TactileCard {
                Text("Geri Bildirim / Geliştiriciye Yaz", color = c.text1, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                Spacer(Modifier.height(4.dp))
                Text(
                    "Sorun, öneri veya hata bildirimi için doğrudan GitHub Issues sayfasını açabilir ya da şifresiz tanı bilgisini panoya kopyalayabilirsiniz. Hiçbir veri otomatik gönderilmez; TC, şifre, ad veya IP içermez.",
                    color = c.text2,
                    fontSize = 11.sp,
                )
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = onReportIssue,
                        modifier = Modifier.weight(1.25f),
                        shape = RoundedCornerShape(4.dp),
                        border = BorderStroke(1.dp, c.olive),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    ) {
                        Text("GitHub'da Sorun Bildir", color = c.olive, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = onCopyDiagnostics,
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(4.dp),
                        border = BorderStroke(1.dp, c.borderStrong),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                    ) {
                        Text("Tanı Kopyala", color = c.text1, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    }
                }
            }
        }

        // Live Sanitized Log Console
        item {
            TactileCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Sistem Günlüğü (Şifresiz)", color = c.text1, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                    TextButton(onClick = onClearLogs) {
                        Text("Temizle", color = c.text2, fontSize = 12.sp)
                    }
                }
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(4.dp))
                        .background(c.bgWell)
                        .border(1.dp, c.border, RoundedCornerShape(4.dp))
                        .padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    val tail = state.logs.takeLast(14).reversed()
                    if (tail.isEmpty()) {
                        Text("Henüz kayıt yok.", color = c.text3, fontSize = 11.sp)
                    } else {
                        for (entry in tail) {
                            val col = when (entry.level) {
                                "ok" -> c.olive
                                "warn" -> c.brass
                                "error" -> c.crimson
                                else -> c.text2
                            }
                            Text(
                                "[${entry.timestamp}] ${entry.message}",
                                color = col,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                lineHeight = 15.sp,
                            )
                        }
                    }
                }
            }
        }
    }
}

// ── SHARED SMALL CARDS & DIALOGS ────────────────────────────────────────────

@Composable
private fun TelemetryMiniBox(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    valueColor: Color? = null,
) {
    val c = LocalPulseColors.current
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(4.dp))
            .background(c.bgWell)
            .border(1.dp, c.border, RoundedCornerShape(4.dp))
            .padding(horizontal = 8.dp, vertical = 8.dp),
    ) {
        Text(label, color = c.text3, fontSize = 9.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        Spacer(Modifier.height(3.dp))
        Text(
            value,
            color = valueColor ?: c.text1,
            fontSize = 13.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun VpnQuotaHintCard(onRefresh: () -> Unit) {
    val c = LocalPulseColors.current
    TactileCard(accentBarColor = c.brass, borderColor = c.brass.copy(alpha = 0.7f)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Dns, null, tint = c.brass, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("VPN / WARP / ByeDPI Kotayı Gizliyor Olabilir", color = c.brass, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(4.dp))
        Text(
            "Telefonunuzda aktif bir VPN veya yerel DNS/DPI uygulaması varken internet çalışır ancak wifi.gsb.gov.tr kota sayfası okunamayabilir. Kotayı görmek için geçici duraklatıp Yenile'ye dokunabilirsiniz.",
            color = c.text2,
            fontSize = 12.sp,
        )
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = onRefresh,
            shape = RoundedCornerShape(4.dp),
            border = BorderStroke(1.dp, c.brass),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
        ) {
            Text("Tekrar Kontrol Et", color = c.brass, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun PortalErrorHintCard(errorText: String, onRefresh: () -> Unit) {
    val c = LocalPulseColors.current
    TactileCard(accentBarColor = c.steel, borderColor = c.borderStrong) {
        Text("Portal / Kota Bilgisi Alınamadı", color = c.text1, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(4.dp))
        Text(errorText, color = c.text2, fontSize = 12.sp)
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = onRefresh,
            shape = RoundedCornerShape(4.dp),
            border = BorderStroke(1.dp, c.borderStrong),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
        ) {
            Text("Yenile", color = c.text1, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun DnsHintCard(serverName: String, onOpenSettings: () -> Unit) {
    val c = LocalPulseColors.current
    TactileCard(accentBarColor = c.brass, borderColor = c.brass.copy(alpha = 0.7f)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Dns, null, tint = c.brass, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Özel DNS Portalı Engelliyor Olabilir", color = c.brass, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(4.dp))
        Text(
            "Telefonunuzda Özel DNS (${serverName.ifBlank { "Aktif" }}) açıkken wifi.gsb.gov.tr çözümlenemez. Kotayı görmek için geçici olarak kapatabilirsiniz.",
            color = c.text2,
            fontSize = 12.sp,
        )
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = onOpenSettings,
            shape = RoundedCornerShape(4.dp),
            border = BorderStroke(1.dp, c.brass),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
        ) {
            Text("Özel DNS Ayarlarını Aç", color = c.brass, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun YieldedNoticeCard(message: String, onTakeOver: () -> Unit) {
    val c = LocalPulseColors.current
    TactileCard(accentBarColor = c.steel, borderColor = c.steel.copy(alpha = 0.65f)) {
        Text("Oturum Başka Cihazda — Auto-Pilot Beklemede", color = c.steel, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(4.dp))
        Text(
            message.ifBlank { "Diğer cihazınızla paslaşma olmaması için arka plan bağlantısı duraklatıldı." },
            color = c.text2,
            fontSize = 12.sp,
        )
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = onTakeOver,
            shape = RoundedCornerShape(4.dp),
            border = BorderStroke(1.dp, c.steel),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
        ) {
            Text("Bu Telefona Geç", color = c.steel, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun SslErrorNoticeCard(
    errorDetail: String,
    onOpenAppSettings: () -> Unit,
    onEnableInsecureSslAndRetry: () -> Unit,
    onCopyDiagnostics: () -> Unit,
) {
    val c = LocalPulseColors.current
    var showRiskConfirm by remember { mutableStateOf(false) }

    if (showRiskConfirm) {
        AlertDialog(
            onDismissRequest = { showRiskConfirm = false },
            containerColor = c.bgPanel,
            titleContentColor = c.text1,
            textContentColor = c.text2,
            title = { Text("Yedek SSL Modunu Aç (Riskli)", fontWeight = FontWeight.Bold) },
            text = {
                Text(
                    "Bu seçenek yalnızca wifi.gsb.gov.tr için sertifika doğrulamasını esnetir. Ortak Wi-Fi ağında sahte erişim noktasına (MITM) karşı koruma zayıflar. Yalnızca resmi yurt ağına bağlı olduğunuzdan eminseniz onaylayın.",
                    fontSize = 13.sp,
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showRiskConfirm = false
                        onEnableInsecureSslAndRetry()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = c.crimson, contentColor = c.primaryButtonFg),
                ) {
                    Text("Riski Anladım, Tekrar Dene", fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showRiskConfirm = false }) {
                    Text("Vazgeç", color = c.text2)
                }
            },
        )
    }

    TactileCard(accentBarColor = c.crimson, borderColor = c.crimson) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Lock, null, tint = c.crimson, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(6.dp))
            Text("SSL Sertifikası Doğrulanamadı", color = c.crimson, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(4.dp))
        Text(
            "Güvenlik gereği TC/şifreniz gönderilmedi. Cihazınızın tarih/saati yanlışsa düzeltin veya sahte ağda olmadığınızdan eminseniz Ayarlar'dan yedek SSL modunu inceleyin.",
            color = c.text2,
            fontSize = 12.sp,
        )
        if (errorDetail.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(4.dp))
                    .background(c.bgWell)
                    .border(1.dp, c.border, RoundedCornerShape(4.dp))
                    .padding(8.dp)
            ) {
                Text(
                    text = errorDetail,
                    color = c.text2,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    lineHeight = 14.sp,
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = onOpenAppSettings,
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(4.dp),
                border = BorderStroke(1.dp, c.borderStrong),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
            ) {
                Text("Ayarları Aç", color = c.text1, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
            OutlinedButton(
                onClick = { showRiskConfirm = true },
                modifier = Modifier.weight(1.3f),
                shape = RoundedCornerShape(4.dp),
                border = BorderStroke(1.dp, c.crimson),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
            ) {
                Text("Yedek SSL ile Dene", color = c.crimson, fontSize = 11.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
        }
        if (errorDetail.isNotBlank()) {
            Spacer(Modifier.height(4.dp))
            TextButton(
                onClick = onCopyDiagnostics,
                contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
            ) {
                Text("Teknik Tanıyı Kopyala (Geliştiriciye İlet)", color = c.text3, fontSize = 11.sp)
            }
        }
    }
}

@Composable
private fun CaptchaAlertCard(onOpenBrowser: () -> Unit) {
    val c = LocalPulseColors.current
    TactileCard(accentBarColor = c.crimson, borderColor = c.crimson) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.WarningAmber, null, tint = c.crimson, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Güvenlik Doğrulaması (CAPTCHA)", color = c.crimson, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(4.dp))
        Text("GSB portalı doğrulama kodu istedi. Tarayıcıdan tek seferlik tamamlayabilirsiniz.", color = c.text2, fontSize = 12.sp)
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = onOpenBrowser,
            shape = RoundedCornerShape(4.dp),
            border = BorderStroke(1.dp, c.crimson),
        ) {
            Text("Tarayıcıda Aç", color = c.crimson, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun SurveyAlertCard(onOpenBrowser: () -> Unit) {
    val c = LocalPulseColors.current
    TactileCard(accentBarColor = c.brass, borderColor = c.brass) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.WarningAmber, null, tint = c.brass, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("GSB Portalı Zorunlu Anket İstiyor", color = c.brass, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(4.dp))
        Text("Bağlantı için tarayıcıda wifi.gsb.gov.tr adresini açıp anketi tamamlamanız gerekiyor.", color = c.text2, fontSize = 12.sp)
        Spacer(Modifier.height(8.dp))
        OutlinedButton(
            onClick = onOpenBrowser,
            shape = RoundedCornerShape(4.dp),
            border = BorderStroke(1.dp, c.brass),
        ) {
            Text("Tarayıcıda Aç", color = c.brass, fontSize = 12.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun SocialQuotaNoticeCard(remainingMb: Double) {
    val c = LocalPulseColors.current
    val isEmpty = remainingMb <= 1.0
    val accent = if (isEmpty) c.crimson else c.brass
    TactileCard(accentBarColor = accent, borderColor = accent) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.WarningAmber, null, tint = accent, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(
                if (isEmpty) "Sosyal Medya Kotanız Bitti" else "Sosyal Medya Kotanız Azaldı",
                color = accent,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(
            if (isEmpty) {
                "Genel kotanız dursa bile sosyal medya uygulamalarında kesinti yaşanabilir."
            } else {
                "Kalan sosyal medya kotanız: ${formatQuotaGb(remainingMb)}."
            },
            color = c.text2,
            fontSize = 12.sp,
        )
    }
}

@Composable
private fun SettingSwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val c = LocalPulseColors.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 10.dp)) {
            Text(title, color = c.text1, fontSize = 13.sp, fontWeight = FontWeight.Bold)
            Text(subtitle, color = c.text2, fontSize = 11.sp)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(checkedTrackColor = c.olive),
        )
    }
}

@Composable
fun KickConfirmDialog(
    pending: PendingKickContext,
    onConfirm: (rememberAuto: Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val c = LocalPulseColors.current
    var rememberAuto by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = c.bgPanel,
        titleContentColor = c.text1,
        textContentColor = c.text2,
        title = { Text("Başka Bir Cihaz Bağlı!", fontWeight = FontWeight.Bold) },
        text = {
            Column {
                Text(
                    "GSB hesabınızda başka bir cihazda aktif oturum tespit edildi. Diğer cihazın bağlantısını kesip bu telefonla giriş yapmak ister misiniz?",
                    fontSize = 13.sp,
                )
                Spacer(Modifier.height(10.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(4.dp))
                        .background(c.bgWell)
                        .border(1.dp, c.border, RoundedCornerShape(4.dp))
                        .padding(10.dp)
                ) {
                    Text(pending.deviceSummary, color = c.brass, fontSize = 12.sp)
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.clickable { rememberAuto = !rememberAuto },
                ) {
                    Checkbox(
                        checked = rememberAuto,
                        onCheckedChange = { rememberAuto = it },
                        colors = CheckboxDefaults.colors(checkedColor = c.olive),
                    )
                    Text("Bundan sonra sorma, her zaman otomatik at", color = c.text1, fontSize = 12.sp)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(rememberAuto) },
                colors = ButtonDefaults.buttonColors(containerColor = c.brass, contentColor = c.primaryButtonFg),
            ) {
                Text("Diğer Cihazı At ve Bağlan", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("İptal", color = c.text2)
            }
        },
    )
}

@Composable
fun AddAccountDialog(
    editingAccount: AccountSafe? = null,
    onSave: (label: String, tc: String, password: String) -> String?,
    onDismiss: () -> Unit,
) {
    val c = LocalPulseColors.current
    val isEdit = editingAccount != null
    var label by remember(editingAccount?.id) { mutableStateOf(editingAccount?.label.orEmpty()) }
    var tc by remember(editingAccount?.id) { mutableStateOf("") }
    var password by remember(editingAccount?.id) { mutableStateOf("") }
    var showPw by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    val tfColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = c.olive,
        unfocusedBorderColor = c.borderStrong,
        focusedTextColor = c.text1,
        unfocusedTextColor = c.text1,
        focusedLabelColor = c.olive,
        unfocusedLabelColor = c.text2,
    )

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = c.bgPanel,
        titleContentColor = c.text1,
        title = { Text(if (isEdit) "GSB Hesabını Düzenle" else "Yeni GSB Hesabı Ekle", fontWeight = FontWeight.Bold) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    if (isEdit) "Değiştirmek istemediğiniz TC veya şifre alanını boş bırakabilirsiniz."
                    else "Bilgileriniz yalnızca bu telefonda Android Keystore ile şifrelenerek saklanır.",
                    color = c.text2,
                    fontSize = 12.sp,
                )
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it },
                    label = { Text("Hesap Adı (Örn: Ana Hesap)") },
                    singleLine = true,
                    colors = tfColors,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = tc,
                    onValueChange = { if (it.length <= 11 && it.all(Char::isDigit)) tc = it },
                    label = {
                        Text(
                            if (isEdit) "Yeni T.C. Kimlik (Boş = Değişmez)"
                            else "T.C. Kimlik Numarası (11 hane)"
                        )
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    colors = tfColors,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = {
                        Text(
                            if (isEdit) "Yeni GSB Wi-Fi Şifresi (Boş = Değişmez)"
                            else "GSB Wi-Fi Şifresi"
                        )
                    },
                    singleLine = true,
                    visualTransformation = if (showPw) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showPw = !showPw }) {
                            Icon(
                                if (showPw) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = null,
                                tint = c.text2,
                            )
                        }
                    },
                    colors = tfColors,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (!error.isNullOrBlank()) {
                    Text(error!!, color = c.crimson, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val err = onSave(label, tc, password)
                    if (err == null) onDismiss() else error = err
                },
                colors = ButtonDefaults.buttonColors(containerColor = c.olive, contentColor = c.primaryButtonFg),
            ) {
                Text(if (isEdit) "Güncelle" else "Şifreli Kaydet", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Vazgeç", color = c.text2)
            }
        },
    )
}
