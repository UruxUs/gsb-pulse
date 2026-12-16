package com.gsbpulse.android.network

import com.gsbpulse.android.data.SpeedTestResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Quota-friendly Wi-Fi Speed Test (~1.8 MB total transfer).
 * Measures Ping + Download + Upload strictly over the active Wi-Fi interface.
 */
class SpeedTester(private val binder: WifiNetworkBinder) {

    suspend fun run(onProgress: (SpeedTestResult) -> Unit): SpeedTestResult = withContext(Dispatchers.IO) {
        val client = binder.applyWifiBinding(
            OkHttpClient.Builder()
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .writeTimeout(10, TimeUnit.SECONDS)
        ).build()

        var pingMs: Int? = null
        var dlMbps: Double? = null
        var ulMbps: Double? = null
        var usedBytes = 0L

        // 1) Ping (3 quick probes, take median)
        onProgress(SpeedTestResult(running = true, stage = "Gecikme (Ping) ölçülüyor…"))
        val pings = mutableListOf<Int>()
        for (i in 0 until 3) {
            val t0 = System.nanoTime()
            runCatching {
                val req = Request.Builder()
                    .url("https://speed.cloudflare.com/__down?bytes=0")
                    .header("Cache-Control", "no-store")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        pings.add(((System.nanoTime() - t0) / 1_000_000L).toInt().coerceAtLeast(1))
                    }
                }
            }
        }
        if (pings.isNotEmpty()) {
            pings.sort()
            pingMs = pings[pings.size / 2]
        }

        // 2) Quota-friendly Download (~1.5 MB)
        onProgress(
            SpeedTestResult(
                running = true,
                stage = "İndirme hızı ölçülüyor (~1.5 MB)…",
                pingMs = pingMs,
            )
        )
        runCatching {
            val bytesTarget = 1_500_000
            val req = Request.Builder()
                .url("https://speed.cloudflare.com/__down?bytes=$bytesTarget")
                .header("Cache-Control", "no-store")
                .build()
            val t0 = System.nanoTime()
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val stream = resp.body?.byteStream()
                    val buf = ByteArray(16384)
                    var total = 0L
                    if (stream != null) {
                        while (true) {
                            val r = stream.read(buf)
                            if (r <= 0) break
                            total += r
                        }
                    }
                    val sec = ((System.nanoTime() - t0) / 1_000_000_000.0).coerceAtLeast(0.05)
                    usedBytes += total
                    dlMbps = ((total * 8.0) / sec / 1_000_000.0 * 10.0).roundToInt() / 10.0
                }
            }
        }

        // 3) Quota-friendly Upload (~350 KB)
        onProgress(
            SpeedTestResult(
                running = true,
                stage = "Yükleme hızı ölçülüyor (~350 KB)…",
                pingMs = pingMs,
                downloadMbps = dlMbps,
                dataUsedMb = usedBytes / (1024.0 * 1024.0),
            )
        )
        runCatching {
            val payload = ByteArray(350_000) { 0x41 }
            val body = payload.toRequestBody("application/octet-stream".toMediaType())
            val req = Request.Builder()
                .url("https://speed.cloudflare.com/__up")
                .post(body)
                .build()
            val t0 = System.nanoTime()
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val sec = ((System.nanoTime() - t0) / 1_000_000_000.0).coerceAtLeast(0.05)
                    usedBytes += payload.size
                    ulMbps = ((payload.size * 8.0) / sec / 1_000_000.0 * 10.0).roundToInt() / 10.0
                }
            }
        }

        val err = if (dlMbps == null && pingMs == null) {
            "Hız testi sunucusuna ulaşılamadı. GSB oturumunuzun aktif olduğundan emin olun."
        } else {
            ""
        }

        val finalResult = SpeedTestResult(
            running = false,
            stage = if (err.isEmpty()) "Tamamlandı" else "Hata",
            downloadMbps = dlMbps,
            uploadMbps = ulMbps,
            pingMs = pingMs,
            dataUsedMb = ((usedBytes / (1024.0 * 1024.0)) * 100.0).roundToInt() / 100.0,
            error = err,
        )
        onProgress(finalResult)
        finalResult
    }
}
