package com.gsbpulse.android.radar

import android.annotation.SuppressLint
import android.content.Context
import android.net.MacAddress
import android.net.wifi.ScanResult
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSuggestion
import android.os.Build
import com.gsbpulse.android.data.AccessPointItem
import java.security.MessageDigest
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Android Wi-Fi 5 GHz / 2.4 GHz Access Point Radar Scanner & Full-Internet Suggestion Connector.
 *
 * Uses WifiNetworkSuggestion (API 29+) WITHOUT removeCapability(NET_CAPABILITY_INTERNET)
 * so Android never traps the user in a no-internet "GSB-PULSE ile bağlandı" peer-to-peer session.
 */
class WifiRadarScanner(private val context: Context) {

    private val wifiManager =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

    private var lastSuggestion: Any? = null

    data class ConnectOutcome(
        val ok: Boolean,
        val message: String,
        val openWifiPanel: Boolean = false,
    )

    companion object {
        fun rssiToPercent(rssi: Int): Int {
            if (rssi <= -120) return 0
            return ((rssi + 100) * 100 / 50).coerceIn(0, 100)
        }

        fun frequencyToChannel(freq: Int): Int = when {
            freq == 2484 -> 14
            freq in 2412..2472 -> (freq - 2407) / 5
            freq in 5170..5885 -> (freq - 5000) / 5
            freq in 5955..7115 -> (freq - 5950) / 5
            else -> 0
        }
    }

    data class ScanOutput(
        val ok: Boolean,
        val aps: List<AccessPointItem> = emptyList(),
        val gsbCount: Int = 0,
        val error: String = "",
    )

    @Suppress("DEPRECATION")
    @SuppressLint("MissingPermission")
    fun scan(currentBssid: String = "", triggerActiveScan: Boolean = true): ScanOutput {
        if (!wifiManager.isWifiEnabled) {
            return ScanOutput(ok = false, error = "Wi-Fi kapalı. Modemleri taramak için Wi-Fi'yi açın.")
        }
        return try {
            if (triggerActiveScan) {
                runCatching { wifiManager.startScan() }
            }
            val rawResults = wifiManager.scanResults ?: emptyList()
            val curLow = currentBssid.lowercase()

            val mapped = rawResults.mapNotNull { sr ->
                val bssid = sr.BSSID?.lowercase()?.trim().orEmpty()
                if (bssid.isBlank()) return@mapNotNull null
                val ssid = extractSsid(sr)
                val sig = rssiToPercent(sr.level)
                val freq = sr.frequency
                val is5g = freq >= 4900
                val band = when {
                    freq >= 5925 -> "6 GHz"
                    freq >= 4900 -> "5 GHz"
                    freq in 2400..2500 -> "2.4 GHz"
                    else -> "—"
                }
                val channel = frequencyToChannel(freq)
                val standard = wifiStandardLabel(sr)
                val isGsb = ssid.lowercase().contains("gsb") || ssid.lowercase().contains("kyk")

                // Smart AP scoring (matches desktop algorithm: signal + 5GHz bonus + Wi-Fi 6/5 bonus)
                var score = (sig * 0.68).toInt()
                if (is5g && sig >= 32) score += 22
                else if (is5g) score += 10
                if (standard.contains("Wi-Fi 6")) score += 8
                else if (standard.contains("ac")) score += 5
                score = score.coerceIn(1, 99)

                val (rx, ry) = deterministicRadarCoords(bssid, sig)

                AccessPointItem(
                    ssid = ssid.ifBlank { "(Gizli Ağ)" },
                    bssid = bssid,
                    signalPercent = sig,
                    rssiDbm = sr.level,
                    frequencyMhz = freq,
                    channel = channel,
                    band = band,
                    is5Ghz = is5g,
                    standard = standard,
                    isGsb = isGsb,
                    isCurrent = curLow.isNotBlank() && bssid == curLow,
                    score = score,
                    recommended = false,
                    radarX = rx,
                    radarY = ry,
                )
            }
                .distinctBy { it.bssid }
                .sortedWith(
                    compareByDescending<AccessPointItem> { it.isGsb }
                        .thenByDescending { it.score }
                        .thenByDescending { it.signalPercent }
                )

            val gsbBestBssid = mapped.firstOrNull { it.isGsb }?.bssid ?: mapped.firstOrNull()?.bssid
            val finalList = mapped.map { ap ->
                ap.copy(recommended = ap.bssid == gsbBestBssid)
            }
            val gsbCount = finalList.count { it.isGsb }
            ScanOutput(ok = true, aps = finalList, gsbCount = gsbCount)
        } catch (_: SecurityException) {
            ScanOutput(
                ok = false,
                error = "Wi-Fi modemlerini görmek için Konum / Yakındaki Wi-Fi izni gerekiyor.",
            )
        } catch (e: Exception) {
            ScanOutput(ok = false, error = "Modem taraması başarısız: ${e.message ?: e::class.java.simpleName}")
        }
    }

    /**
     * Request switching to a GSB access point using WifiNetworkSuggestion (API 29+) with full
     * internet routing intact. For non-GSB / password-protected networks or Android 8-9, opens
     * the native Android Wi-Fi panel cleanly so the user gets full normal internet connectivity.
     */
    fun connectToBssid(ssid: String, bssid: String, isGsb: Boolean = true): ConnectOutcome {
        if (!isGsb || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return ConnectOutcome(
                ok = true,
                message = "Tam internet bağlantısı için Android Wi-Fi paneli açılıyor — '$ssid' ağını oradan seçin.",
                openWifiPanel = true,
            )
        }
        val mac = runCatching { MacAddress.fromString(bssid) }.getOrNull()
            ?: return ConnectOutcome(ok = false, message = "Geçersiz modem MAC (BSSID) adresi.")

        return try {
            val suggestion = WifiNetworkSuggestion.Builder()
                .setSsid(ssid)
                .setBssid(mac)
                .build()

            (lastSuggestion as? WifiNetworkSuggestion)?.let { prev ->
                runCatching { wifiManager.removeNetworkSuggestions(listOf(prev)) }
            }

            val status = wifiManager.addNetworkSuggestions(listOf(suggestion))
            if (status == WifiManager.STATUS_NETWORK_SUGGESTIONS_SUCCESS ||
                status == WifiManager.STATUS_NETWORK_SUGGESTIONS_ERROR_ADD_DUPLICATE
            ) {
                lastSuggestion = suggestion
                ConnectOutcome(
                    ok = true,
                    message = "Android'e $ssid ($bssid) önerisi eklendi (tam internetli). Birkaç saniye içinde geçmezse Wi-Fi panelinden seçebilirsiniz.",
                    openWifiPanel = false,
                )
            } else {
                ConnectOutcome(
                    ok = false,
                    message = "Android otomatik modem önerisini kabul etmedi — Wi-Fi panelinden seçebilirsiniz.",
                    openWifiPanel = true,
                )
            }
        } catch (_: SecurityException) {
            ConnectOutcome(
                ok = false,
                message = "Modem önerisi için izin gerekiyor — Wi-Fi paneli açılıyor.",
                openWifiPanel = true,
            )
        } catch (e: Exception) {
            ConnectOutcome(
                ok = false,
                message = "Modem önerisi eklenemedi (${e::class.java.simpleName}) — Wi-Fi panelinden seçebilirsiniz.",
                openWifiPanel = true,
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun extractSsid(sr: ScanResult): String {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            sr.wifiSsid?.toString()?.trim()?.removeSurrounding("\"") ?: sr.SSID.orEmpty()
        } else {
            sr.SSID.orEmpty()
        }
    }

    private fun wifiStandardLabel(sr: ScanResult): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return when (sr.wifiStandard) {
                ScanResult.WIFI_STANDARD_11AX -> "Wi-Fi 6 (ax)"
                ScanResult.WIFI_STANDARD_11AC -> "Wi-Fi 5 (ac)"
                ScanResult.WIFI_STANDARD_11N -> "Wi-Fi 4 (n)"
                ScanResult.WIFI_STANDARD_LEGACY -> "802.11g/a"
                else -> if (sr.frequency >= 4900) "802.11ac" else "802.11n"
            }
        }
        return if (sr.frequency >= 4900) "802.11ac" else "802.11n"
    }

    private fun deterministicRadarCoords(bssid: String, signalPct: Int): Pair<Float, Float> {
        val digest = MessageDigest.getInstance("SHA-256").digest(bssid.toByteArray())
        val h = ((digest[0].toInt() and 0xFF) shl 8) or (digest[1].toInt() and 0xFF)
        val angle = (h.toDouble() / 65535.0) * 2.0 * PI
        // Stronger signal = closer to center (radius 0.18 .. 0.88)
        val radius = (0.88 - (signalPct.coerceIn(0, 100) / 100.0) * 0.70).coerceIn(0.16, 0.88)
        return (cos(angle) * radius).toFloat() to (sin(angle) * radius).toFloat()
    }
}
