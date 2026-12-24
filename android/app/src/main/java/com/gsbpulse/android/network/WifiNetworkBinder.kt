package com.gsbpulse.android.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import com.gsbpulse.android.data.InternetProbe
import com.gsbpulse.android.data.WifiInfoState
import com.gsbpulse.android.radar.WifiRadarScanner
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/**
 * Android Wi-Fi Network Binder & Diagnostics.
 *
 * Key Android advantage:
 * Even while Mobile Data (4G/5G) is enabled, binds OkHttp directly to the TRANSPORT_WIFI
 * Network handle so wifi.gsb.gov.tr login & quota work WITHOUT turning off Mobile Data!
 */
class WifiNetworkBinder(private val context: Context) {

    private val connectivityManager =
        context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val wifiManager =
        context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

    @Suppress("DEPRECATION")
    fun findWifiNetwork(): Network? {
        // Check active network first
        val active = connectivityManager.activeNetwork
        if (active != null) {
            val caps = connectivityManager.getNetworkCapabilities(active)
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                return active
            }
        }
        // Fallback: iterate all networks (critical when Wi-Fi is captive-locked & Mobile Data is default!)
        for (net in connectivityManager.allNetworks) {
            val caps = connectivityManager.getNetworkCapabilities(net)
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                return net
            }
        }
        return null
    }

    /**
     * Build an OkHttpClient whose sockets & DNS lookups are pinned to the active Wi-Fi interface
     * whenever Wi-Fi is connected. Falls back to default routing if Wi-Fi is not active.
     */
    fun applyWifiBinding(builder: OkHttpClient.Builder): OkHttpClient.Builder {
        val wifiNet = findWifiNetwork() ?: return builder
        builder.socketFactory(wifiNet.socketFactory)
        builder.dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                return wifiNet.getAllByName(hostname).toList()
            }
        })
        return builder
    }

    @Suppress("DEPRECATION")
    fun getWifiInfoState(): WifiInfoState {
        val wifiNet = findWifiNetwork()
        val linkProps = wifiNet?.let { connectivityManager.getLinkProperties(it) }
        val privateDnsActive = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            linkProps?.isPrivateDnsActive == true
        } else {
            false
        }
        val privateDnsServer = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            linkProps?.privateDnsServerName.orEmpty()
        } else {
            ""
        }
        val dnsServers = linkProps?.dnsServers?.mapNotNull { it.hostAddress }.orEmpty()
        val vpnActive = isVpnActive()

        val wifiCaps = wifiNet?.let { connectivityManager.getNetworkCapabilities(it) }
        val transportWifiInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            wifiCaps?.transportInfo as? WifiInfo
        } else {
            null
        }
        val legacyInfo = try {
            wifiManager.connectionInfo
        } catch (_: SecurityException) {
            null
        }
        // Prefer the WifiInfo that actually exposes the SSID (Android 12+ may redact one of them).
        fun hasUsableSsid(w: WifiInfo?): Boolean {
            val s = w?.ssid?.trim()?.removeSurrounding("\"").orEmpty()
            return s.isNotBlank() && s != "<unknown ssid>" && s != "0x"
        }
        val info = when {
            hasUsableSsid(legacyInfo) -> legacyInfo
            hasUsableSsid(transportWifiInfo) -> transportWifiInfo
            else -> legacyInfo ?: transportWifiInfo
        }

        val rawSsid = info?.ssid?.trim()?.removeSurrounding("\"") ?: ""
        val ssid = if (rawSsid == "<unknown ssid>" || rawSsid == "0x") "" else rawSsid
        val bssid = info?.bssid?.takeIf { it != "02:00:00:00:00:00" }?.lowercase() ?: ""
        val rssi = info?.rssi ?: -100
        val freq = info?.frequency ?: 0
        val speed = info?.linkSpeed ?: 0

        val connected = wifiNet != null || (info != null && info.networkId != -1)
        val signalPct = if (connected) {
            WifiRadarScanner.rssiToPercent(rssi)
        } else {
            0
        }
        val band = when {
            freq >= 5925 -> "6 GHz"
            freq >= 4900 -> "5 GHz"
            freq in 2400..2500 -> "2.4 GHz"
            else -> ""
        }
        val isGsb = ssid.lowercase().contains("gsb") || ssid.lowercase().contains("kyk")

        return WifiInfoState(
            connected = connected,
            ssid = ssid,
            bssid = bssid,
            signalPercent = signalPct,
            rssiDbm = rssi,
            frequencyMhz = freq,
            band = band,
            linkSpeedMbps = speed,
            isGsbNetwork = isGsb,
            privateDnsActive = privateDnsActive,
            privateDnsServer = privateDnsServer,
            vpnActive = vpnActive,
            dnsServers = dnsServers,
            hasWifiNetworkHandle = wifiNet != null,
        )
    }

    @Suppress("DEPRECATION")
    fun isVpnActive(): Boolean {
        val active = connectivityManager.activeNetwork
        if (active != null) {
            val caps = connectivityManager.getNetworkCapabilities(active)
            if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return true
        }
        return connectivityManager.allNetworks.any { net ->
            connectivityManager.getNetworkCapabilities(net)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
        }
    }

    /**
     * Probe real internet connectivity & captive-portal status over Wi-Fi (with VPN & Android
     * NET_CAPABILITY_VALIDATED awareness so active VPN/WARP/ByeDPI or brief congestion never
     * causes false "offline" reconnect loops).
     */
    fun probeInternet(timeoutMs: Long = 4500L): InternetProbe {
        val wifiNet = findWifiNetwork()
        val wifiCaps = wifiNet?.let { connectivityManager.getNetworkCapabilities(it) }
        val osCaptivePortal = wifiCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) == true
        val osValidated = wifiCaps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true

        val client = applyWifiBinding(
            OkHttpClient.Builder()
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
        ).build()

        val urls = listOf(
            "http://connectivitycheck.gstatic.com/generate_204",
            "http://clients3.google.com/generate_204",
        )
        for (url in urls) {
            val t0 = System.nanoTime()
            try {
                val req = Request.Builder()
                    .url(url)
                    .header("User-Agent", "GSBPulse-Android/2.1")
                    .build()
                client.newCall(req).execute().use { resp ->
                    val elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).toInt().coerceAtLeast(1)
                    if (resp.code == 204) {
                        return InternetProbe(online = true, captivePortal = false, latencyMs = elapsedMs)
                    }
                    if (resp.code in 300..399 || resp.code == 200) {
                        return InternetProbe(online = false, captivePortal = true, latencyMs = elapsedMs)
                    }
                }
            } catch (_: Exception) {
                continue
            }
        }

        // If a VPN (WARP / ByeDPI / etc.) is active, raw Wi-Fi binding may be blocked by VPN policy;
        // verify actual internet through the default (VPN) route before claiming offline!
        if (isVpnActive()) {
            val defaultClient = OkHttpClient.Builder()
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
            val t0 = System.nanoTime()
            runCatching {
                val req = Request.Builder()
                    .url(urls.first())
                    .header("User-Agent", "GSBPulse-Android/2.1")
                    .build()
                defaultClient.newCall(req).execute().use { resp ->
                    val elapsedMs = ((System.nanoTime() - t0) / 1_000_000L).toInt().coerceAtLeast(1)
                    if (resp.code == 204) {
                        return InternetProbe(online = true, captivePortal = false, latencyMs = elapsedMs)
                    }
                }
            }
        }

        // Respect Android's own network validation when probes timed out transiently
        if (osValidated && !osCaptivePortal) {
            return InternetProbe(online = true, captivePortal = false, latencyMs = null)
        }

        return InternetProbe(online = false, captivePortal = osCaptivePortal, latencyMs = null)
    }
}
