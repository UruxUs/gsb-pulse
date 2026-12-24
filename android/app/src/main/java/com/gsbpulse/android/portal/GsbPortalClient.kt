package com.gsbpulse.android.portal

import android.annotation.SuppressLint
import android.content.Context
import com.gsbpulse.android.data.LoginOutcome
import com.gsbpulse.android.data.LoginResult
import com.gsbpulse.android.data.OtherDevicePolicy
import com.gsbpulse.android.data.PendingKickContext
import com.gsbpulse.android.data.PortalStatus
import com.gsbpulse.android.network.WifiNetworkBinder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.math.min
import kotlin.math.pow
import kotlin.random.Random

/**
 * Native Kotlin GSB Wi-Fi (wifi.gsb.gov.tr) HTTP + PrimeFaces engine.
 *
 * Security guarantees:
 * - Strictly pinned to https://wifi.gsb.gov.tr (never posts credentials cross-host)
 * - Captive-portal SSL fallback is ONLY allowed on wifi.gsb.gov.tr
 * - Never bypasses CAPTCHA
 * - Automatically binds sockets & DNS to the active Android Wi-Fi network handle
 */
class GsbPortalClient(
    private val context: Context,
    private val binder: WifiNetworkBinder,
    private val logCallback: ((level: String, msg: String) -> Unit)? = null,
) {
    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    }

    private val strictTrustManager: GsbTrustManager by lazy {
        val tm = GsbTrustManager.getInstance(context)
        log("info", "Sıkı TLS deposu hazır (Sistem + ${tm.loadedMozillaRootCount} Mozilla kök CA).")
        tm
    }

    private val strictSslSocketFactory by lazy {
        strictTrustManager.createSslSocketFactory()
    }

    @Volatile
    var lastSslErrorDetail: String = ""
        private set

    private fun log(level: String, msg: String) {
        logCallback?.invoke(level, msg)
    }

    private class MemoryCookieJar(initial: Map<String, String> = emptyMap()) : CookieJar {
        private val store = ConcurrentHashMap<String, String>().apply { putAll(initial) }

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            if (!url.host.equals("wifi.gsb.gov.tr", ignoreCase = true)) return
            for (c in cookies) {
                store[c.name] = c.value
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            if (!url.host.equals("wifi.gsb.gov.tr", ignoreCase = true)) return emptyList()
            return store.map { (k, v) ->
                Cookie.Builder().name(k).value(v).domain(url.host).path("/").build()
            }
        }

        fun snapshot(): Map<String, String> = HashMap(store)
    }

    @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
    private fun buildClient(
        jar: MemoryCookieJar,
        connectSec: Long,
        readSec: Long,
        followRedirects: Boolean,
        insecurePortalSsl: Boolean = false,
    ): OkHttpClient {
        val b = OkHttpClient.Builder()
            .cookieJar(jar)
            .connectTimeout(connectSec, TimeUnit.SECONDS)
            .readTimeout(readSec, TimeUnit.SECONDS)
            .writeTimeout(readSec, TimeUnit.SECONDS)
            .followRedirects(followRedirects)
            .followSslRedirects(followRedirects)

        binder.applyWifiBinding(b)

        if (insecurePortalSsl) {
            // Only ever instantiated for https://wifi.gsb.gov.tr after user explicitly opts in
            val tm = object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            }
            val ctx = SSLContext.getInstance("TLS").apply {
                init(null, arrayOf<TrustManager>(tm), SecureRandom())
            }
            b.sslSocketFactory(ctx.socketFactory, tm)
            b.hostnameVerifier { hostname, _ -> hostname.equals("wifi.gsb.gov.tr", ignoreCase = true) }
        } else {
            // Strict TLS using Android System+User CAs + full bundled official Mozilla Root CA store
            // OkHttp's strict default hostname verifier (OkHostnameVerifier) remains active!
            b.sslSocketFactory(strictSslSocketFactory, strictTrustManager)
        }
        return b.build()
    }

    private data class HttpResult(
        val code: Int,
        val finalUrl: String,
        val location: String,
        val body: String,
    )

    private fun executeSafe(
        jar: MemoryCookieJar,
        request: Request,
        connectSec: Long,
        readSec: Long,
        followRedirects: Boolean,
        allowInsecureSsl: Boolean = false,
    ): HttpResult {
        val urlStr = request.url.toString()
        if (!GsbPortalParser.isSameHost(urlStr)) {
            throw SecurityException("Güvenlik engeli: izin verilmeyen hedef ($urlStr)")
        }

        fun runWith(insecure: Boolean): HttpResult {
            val client = buildClient(jar, connectSec, readSec, followRedirects, insecurePortalSsl = insecure)
            client.newCall(request).execute().use { resp: Response ->
                val finalUrl = resp.request.url.toString()
                val loc = resp.header("Location").orEmpty()
                val body = resp.body?.string().orEmpty()
                return HttpResult(resp.code, finalUrl, loc, body)
            }
        }

        return try {
            val res = runWith(false)
            lastSslErrorDetail = ""
            res
        } catch (sslErr: SSLException) {
            if (!GsbPortalParser.isCertificateVerificationError(sslErr)) {
                // Transient TLS handshake drop (e.g. evening congestion / connection reset / EOF)
                // — do NOT treat as rogue certificate or fall back to insecure SSL; let retry loop handle it!
                throw sslErr
            }
            val detail = GsbTrustManager.formatDiagnostic(sslErr, strictTrustManager.lastRejectedCertSummary)
            lastSslErrorDetail = detail
            if (allowInsecureSsl) {
                log("warn", "Kullanıcı izniyle wifi.gsb.gov.tr için yedek SSL modu kullanılıyor… ($detail)")
                runWith(true)
            } else {
                log("error", "SSL sertifikası doğrulanamadı — güvenlik nedeniyle işlem durduruldu. ($detail)")
                throw sslErr
            }
        }
    }

    private fun baseHeaders(builder: Request.Builder): Request.Builder = builder
        .header("User-Agent", USER_AGENT)
        .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        .header("Accept-Language", "tr-TR,tr;q=0.9,en-US;q=0.7,en;q=0.5")

    suspend fun fetchStatus(timeoutSec: Long = 7L, allowInsecureSsl: Boolean = false): PortalStatus = withContext(Dispatchers.IO) {
        val jar = MemoryCookieJar()
        try {
            val req = baseHeaders(Request.Builder().url(GsbPortalParser.INDEX_URL)).get().build()
            val resp = executeSafe(jar, req, timeoutSec, timeoutSec, followRedirects = true, allowInsecureSsl = allowInsecureSsl)
            if (!GsbPortalParser.isSameHost(resp.finalUrl)) {
                return@withContext PortalStatus(reachable = false, authenticated = false, error = "Portal farklı adrese yönlendirdi.")
            }
            if (resp.code >= 400) {
                return@withContext PortalStatus(reachable = true, authenticated = false, error = "HTTP ${resp.code}")
            }
            val parsed = GsbPortalParser.parseIndexPage(resp.body)
            if (!parsed.authenticated && GsbPortalParser.pageHasSurvey(resp.body, resp.finalUrl)) {
                return@withContext PortalStatus(
                    reachable = true,
                    authenticated = false,
                    error = "SURVEY_REQUIRED:GSB portalı zorunlu anket doldurmanızı istiyor.",
                )
            }
            if (parsed.authenticated && parsed.packages.isEmpty()) {
                // Some dorm nodes render index shell before quota rows populate; retry once cleanly
                delay(650L)
                runCatching {
                    val req2 = baseHeaders(Request.Builder().url(GsbPortalParser.INDEX_URL)).get().build()
                    val r2 = executeSafe(jar, req2, timeoutSec, timeoutSec, followRedirects = true, allowInsecureSsl = allowInsecureSsl)
                    val p2 = GsbPortalParser.parseIndexPage(r2.body)
                    if (p2.authenticated && p2.packages.isNotEmpty()) return@withContext p2
                }
            }
            parsed
        } catch (e: SSLException) {
            if (GsbPortalParser.isCertificateVerificationError(e)) {
                val detail = lastSslErrorDetail.ifBlank {
                    GsbTrustManager.formatDiagnostic(e, strictTrustManager.lastRejectedCertSummary)
                }
                PortalStatus(
                    reachable = false,
                    authenticated = false,
                    error = "SSL_CERT_ERROR:$detail",
                )
            } else {
                PortalStatus(
                    reachable = false,
                    authenticated = false,
                    error = "GSB portalı el sıkışma sırasında bağlantıyı kesti (yoğunluk olabilir).",
                )
            }
        } catch (e: Exception) {
            val cls = e::class.java.simpleName
            PortalStatus(reachable = false, authenticated = false, error = "GSB portalına erişilemiyor ($cls)")
        }
    }

    suspend fun executeKick(
        ctx: PendingKickContext,
        timeoutSec: Long = 12L,
        allowInsecureSsl: Boolean = false,
    ): Pair<Boolean, String> =
        withContext(Dispatchers.IO) {
            val jar = MemoryCookieJar(ctx.cookies)
            val form = FormBody.Builder()
                .add("javax.faces.partial.ajax", "true")
                .add("javax.faces.partial.execute", "@all")
                .add("javax.faces.partial.render", "@all")
                .add("javax.faces.source", ctx.sourceId)
                .add(ctx.buttonName, ctx.buttonName)

            val added = mutableSetOf(
                "javax.faces.partial.ajax",
                "javax.faces.partial.execute",
                "javax.faces.partial.render",
                "javax.faces.source",
                ctx.buttonName,
            )
            for ((k, v) in ctx.hiddenInputs) {
                if (k !in added) {
                    form.add(k, v)
                    added.add(k)
                }
            }
            if (ctx.viewState.isNotBlank() && "javax.faces.ViewState" !in added) {
                form.add("javax.faces.ViewState", ctx.viewState)
            }
            if (ctx.formName.isNotBlank() && ctx.formName !in added) {
                form.add(ctx.formName, ctx.formName)
            }

            try {
                val req = baseHeaders(Request.Builder().url(ctx.actionUrl))
                    .post(form.build())
                    .header("Faces-Request", "partial/ajax")
                    .header("X-Requested-With", "XMLHttpRequest")
                    .header("Accept", "application/xml, text/xml, */*; q=0.01")
                    .header("Referer", ctx.refererUrl)
                    .header("Origin", GsbPortalParser.BASE_URL)
                    .build()

                val resp = executeSafe(jar, req, timeoutSec, timeoutSec, followRedirects = false, allowInsecureSsl = allowInsecureSsl)
                log("info", "Diğer cihaz sonlandırma isteği gönderildi (HTTP ${resp.code}).")
                val xmlRed = GsbPortalParser.extractXmlRedirect(resp.body)
                if (xmlRed != null) {
                    val redUrl = GsbPortalParser.resolveUrl(xmlRed)
                    if (GsbPortalParser.isSameHost(redUrl)) {
                        runCatching {
                            val r2 = baseHeaders(Request.Builder().url(redUrl)).get().build()
                            executeSafe(jar, r2, timeoutSec, timeoutSec, followRedirects = true, allowInsecureSsl = allowInsecureSsl)
                        }
                    }
                    return@withContext true to "Diğer cihazın oturumu sonlandırıldı."
                }
                if (resp.code < 400 && "<error" !in resp.body.lowercase(Locale.ROOT)) {
                    return@withContext true to "Diğer cihazın oturumu sonlandırıldı."
                }
                false to "Oturum sonlandırma reddedildi (HTTP ${resp.code})."
            } catch (e: Exception) {
                false to "Oturum sonlandırma ağ hatası: ${e::class.java.simpleName}"
            }
        }

    private suspend fun raceLoginPageGet(
        connectSec: Long,
        readSec: Long,
        allowInsecureSsl: Boolean,
    ): Pair<MemoryCookieJar, HttpResult>? =
        coroutineScope {
            var sslFailure: SSLException? = null
            suspend fun probe(): Pair<MemoryCookieJar, HttpResult>? = withContext(Dispatchers.IO) {
                val j = MemoryCookieJar()
                try {
                    val req = baseHeaders(Request.Builder().url(GsbPortalParser.LOGIN_PAGE_URL)).get().build()
                    val r = executeSafe(j, req, connectSec, readSec, followRedirects = true, allowInsecureSsl = allowInsecureSsl)
                    if (r.code < 500) j to r else null
                } catch (e: SSLException) {
                    if (GsbPortalParser.isCertificateVerificationError(e)) {
                        sslFailure = e
                    }
                    null
                } catch (_: Exception) {
                    null
                }
            }

            val d1 = async { probe() }
            val d2 = async { probe() }
            val first = select {
                d1.onAwait { it }
                d2.onAwait { it }
            }
            if (first != null) {
                d1.cancel()
                d2.cancel()
                first
            } else {
                val second = if (d1.isCompleted) d2.await() else d1.await()
                if (second == null && sslFailure != null) throw sslFailure!!
                second
            }
        }

    suspend fun login(
        tc: String,
        password: String,
        otherDevicePolicy: OtherDevicePolicy = OtherDevicePolicy.ASK,
        maxRetries: Int = 6,
        peakHourMode: Boolean = true,
        allowInsecureSsl: Boolean = false,
        progressCb: ((String) -> Unit)? = null,
    ): LoginResult = withContext(Dispatchers.IO) {
        val cleanTc = tc.trim()
        val cleanPw = password.trim()
        if (cleanTc.isEmpty() || cleanPw.isEmpty()) {
            return@withContext LoginResult(LoginOutcome.INVALID_CREDENTIALS, "TC Kimlik veya şifre eksik.")
        }

        fun prog(msg: String) {
            log("info", msg)
            progressCb?.invoke(msg)
        }

        var kickedAlready = false
        var kickCycles = 0
        var consecutiveGetTimeouts = 0
        val totalAttempts = maxRetries.coerceAtLeast(1)

        for (attempt in 1..totalAttempts) {
            val connSec = if (attempt <= 2) 3L else min(5L, 3L + (attempt - 2))
            val readSec = if (attempt <= 2) 4L else min(8L, 4L + (attempt - 2))
            var jar = MemoryCookieJar()

            try {
                var viewState = ""
                val skipGetLogin = peakHourMode && consecutiveGetTimeouts >= 2

                if (!skipGetLogin) {
                    prog("Portal kapısı açılıyor (Deneme $attempt/$totalAttempts)…")
                    val getResp = if (peakHourMode && attempt >= 2) {
                        val raced = raceLoginPageGet(connSec, readSec, allowInsecureSsl)
                            ?: throw java.net.SocketTimeoutException("Çift kapı yarışı zaman aşımı")
                        jar = raced.first
                        raced.second
                    } else {
                        val req = baseHeaders(Request.Builder().url(GsbPortalParser.LOGIN_PAGE_URL)).get().build()
                        executeSafe(jar, req, connSec, readSec, followRedirects = true, allowInsecureSsl = allowInsecureSsl)
                    }

                    consecutiveGetTimeouts = 0

                    if (!GsbPortalParser.pageHasLoginForm(getResp.body)) {
                        val parsed = GsbPortalParser.parseIndexPage(getResp.body)
                        if (parsed.authenticated) {
                            return@withContext LoginResult(
                                outcome = LoginOutcome.ALREADY_CONNECTED,
                                message = "GSB Wi-Fi oturumunuz zaten aktif.",
                                attempts = attempt,
                                portalStatus = parsed,
                            )
                        }
                    }

                    if (GsbPortalParser.pageHasCaptcha(getResp.body)) {
                        return@withContext LoginResult(
                            outcome = LoginOutcome.CAPTCHA_REQUIRED,
                            message = "GSB portalı doğrulama (CAPTCHA) istedi. Lütfen tarayıcıdan tamamlayın.",
                            attempts = attempt,
                        )
                    }

                    viewState = GsbPortalParser.extractViewState(getResp.body)
                } else {
                    prog("Yoğun saat doğrudan giriş deneniyor (Deneme $attempt/$totalAttempts)…")
                }

                val formBuilder = FormBody.Builder()
                    .add("j_username", cleanTc)
                    .add("j_password", cleanPw)
                    .add("submit", "Giriş")
                if (viewState.isNotBlank()) {
                    formBuilder.add("javax.faces.ViewState", viewState)
                }

                prog("Kimlik doğrulama gönderiliyor (Deneme $attempt/$totalAttempts)…")
                val postReq = baseHeaders(Request.Builder().url(GsbPortalParser.LOGIN_POST_URL))
                    .post(formBuilder.build())
                    .header("Referer", GsbPortalParser.LOGIN_PAGE_URL)
                    .header("Origin", GsbPortalParser.BASE_URL)
                    .build()

                val postResp = executeSafe(jar, postReq, connSec, readSec, followRedirects = false, allowInsecureSsl = allowInsecureSsl)
                val targetUrl = if (postResp.location.isNotBlank()) GsbPortalParser.resolveUrl(postResp.location) else ""

                if (targetUrl.isNotBlank() && !GsbPortalParser.isSameHost(targetUrl)) {
                    return@withContext LoginResult(
                        outcome = LoginOutcome.ERROR,
                        message = "Portal beklenmeyen harici adrese yönlendirdi (güvenlik engeli).",
                        attempts = attempt,
                    )
                }

                var body = postResp.body
                var finalUrl = postResp.finalUrl

                if (postResp.code in 300..399 && targetUrl.isNotBlank()) {
                    val lowLoc = targetUrl.lowercase(Locale.ROOT)
                    if (listOf("error", "fail", "hata", "denied").any { it in lowLoc }) {
                        return@withContext LoginResult(
                            outcome = LoginOutcome.INVALID_CREDENTIALS,
                            message = "TC Kimlik numarası veya şifre hatalı.",
                            attempts = attempt,
                        )
                    }
                    val followReq = baseHeaders(Request.Builder().url(targetUrl)).get().build()
                    val followResp = executeSafe(jar, followReq, 6L, 6L, followRedirects = true, allowInsecureSsl = allowInsecureSsl)
                    body = followResp.body
                    finalUrl = followResp.finalUrl
                }

                if (GsbPortalParser.pageHasCaptcha(body)) {
                    return@withContext LoginResult(
                        outcome = LoginOutcome.CAPTCHA_REQUIRED,
                        message = "GSB portalı güvenlik doğrulaması (CAPTCHA) istedi.",
                        attempts = attempt,
                    )
                }

                if (GsbPortalParser.looksLikeMaxDevice(body, targetUrl.ifBlank { finalUrl })) {
                    val pending = GsbPortalParser.parseMaxDeviceForm(
                        cookies = jar.snapshot(),
                        pageHtml = body,
                        refererUrl = targetUrl.ifBlank { finalUrl }.ifBlank { "${GsbPortalParser.BASE_URL}/maksimumCihazHakkiDolu.html" },
                        tc = cleanTc,
                        password = cleanPw,
                    )
                    val summary = pending?.deviceSummary ?: "Başka bir cihazda aktif oturum var."

                    when (otherDevicePolicy) {
                        OtherDevicePolicy.NEVER -> return@withContext LoginResult(
                            outcome = LoginOutcome.OTHER_DEVICE_CONNECTED,
                            message = "Başka bir cihaz bağlı. Ayarınız gereği oturum sonlandırılmadı.",
                            attempts = attempt,
                            deviceSummary = summary,
                        )
                        OtherDevicePolicy.ASK -> {
                            if (pending == null) {
                                return@withContext LoginResult(
                                    outcome = LoginOutcome.OTHER_DEVICE_CONNECTED,
                                    message = "Başka cihaz bağlı ancak sonlandırma formu bulunamadı.",
                                    attempts = attempt,
                                    deviceSummary = summary,
                                )
                            }
                            return@withContext LoginResult(
                                outcome = LoginOutcome.NEEDS_KICK_CONFIRMATION,
                                message = "Başka bir cihaz bağlı. Onayınız bekleniyor.",
                                attempts = attempt,
                                pendingKick = pending,
                                deviceSummary = summary,
                            )
                        }
                        OtherDevicePolicy.AUTO -> {
                            if (pending == null || kickCycles >= 2) {
                                return@withContext LoginResult(
                                    outcome = LoginOutcome.OTHER_DEVICE_CONNECTED,
                                    message = "Diğer cihazın oturumu otomatik olarak sonlandırılamadı.",
                                    attempts = attempt,
                                    deviceSummary = summary,
                                )
                            }
                            kickCycles++
                            prog("Başka cihazda açık oturum bulundu, otomatik sonlandırılıyor…")
                            val (ok, kickMsg) = executeKick(pending, allowInsecureSsl = allowInsecureSsl)
                            if (!ok) {
                                return@withContext LoginResult(LoginOutcome.ERROR, kickMsg, attempts = attempt)
                            }
                            kickedAlready = true
                            prog("Eski oturum kapatıldı, yeni giriş tamamlanıyor…")
                            delay(1450L)
                            continue
                        }
                    }
                }

                val lowBody = body.lowercase(Locale.ROOT)
                if (GsbPortalParser.INVALID_CRED_MARKERS.any { it in lowBody }) {
                    return@withContext LoginResult(
                        outcome = LoginOutcome.INVALID_CREDENTIALS,
                        message = "TC Kimlik numarası veya şifre hatalı.",
                        attempts = attempt,
                    )
                }

                var parsed = GsbPortalParser.parseIndexPage(body)
                if (parsed.authenticated) {
                    if (parsed.packages.isEmpty()) {
                        delay(700L)
                        runCatching {
                            val rq = baseHeaders(Request.Builder().url(GsbPortalParser.INDEX_URL)).get().build()
                            val rs = executeSafe(jar, rq, 6L, 6L, followRedirects = true, allowInsecureSsl = allowInsecureSsl)
                            val p2 = GsbPortalParser.parseIndexPage(rs.body)
                            if (p2.authenticated && p2.packages.isNotEmpty()) parsed = p2
                        }
                    }
                    val msg = if (kickedAlready) {
                        "Diğer cihaz çıkarıldı ve GSB Wi-Fi bağlantısı kuruldu!"
                    } else {
                        "GSB Wi-Fi bağlantısı başarıyla kuruldu!"
                    }
                    return@withContext LoginResult(
                        outcome = LoginOutcome.CONNECTED,
                        message = msg,
                        attempts = attempt,
                        kickedOtherDevice = kickedAlready,
                        portalStatus = parsed,
                    )
                }

                if (GsbPortalParser.pageHasSurvey(body, targetUrl.ifBlank { finalUrl })) {
                    return@withContext LoginResult(
                        outcome = LoginOutcome.SURVEY_REQUIRED,
                        message = "GSB portalı giriş öncesi zorunlu anket doldurmanızı istiyor. Tarayıcıda açıp tamamladıktan sonra tekrar deneyin.",
                        attempts = attempt,
                    )
                }

                val verifyReq = baseHeaders(Request.Builder().url(GsbPortalParser.INDEX_URL)).get().build()
                val verifyResp = executeSafe(jar, verifyReq, 5L, 5L, followRedirects = true, allowInsecureSsl = allowInsecureSsl)
                var parsedVerify = GsbPortalParser.parseIndexPage(verifyResp.body)
                if (parsedVerify.authenticated) {
                    if (parsedVerify.packages.isEmpty()) {
                        delay(700L)
                        runCatching {
                            val rq = baseHeaders(Request.Builder().url(GsbPortalParser.INDEX_URL)).get().build()
                            val rs = executeSafe(jar, rq, 6L, 6L, followRedirects = true, allowInsecureSsl = allowInsecureSsl)
                            val p2 = GsbPortalParser.parseIndexPage(rs.body)
                            if (p2.authenticated && p2.packages.isNotEmpty()) parsedVerify = p2
                        }
                    }
                    val msg = if (kickedAlready) {
                        "Diğer cihaz çıkarıldı ve GSB Wi-Fi bağlantısı kuruldu!"
                    } else {
                        "GSB Wi-Fi bağlantısı başarıyla kuruldu!"
                    }
                    return@withContext LoginResult(
                        outcome = LoginOutcome.CONNECTED,
                        message = msg,
                        attempts = attempt,
                        kickedOtherDevice = kickedAlready,
                        portalStatus = parsedVerify,
                    )
                }
                if (GsbPortalParser.pageHasSurvey(verifyResp.body, verifyResp.finalUrl)) {
                    return@withContext LoginResult(
                        outcome = LoginOutcome.SURVEY_REQUIRED,
                        message = "GSB portalı giriş öncesi zorunlu anket doldurmanızı istiyor. Tarayıcıda açıp tamamladıktan sonra tekrar deneyin.",
                        attempts = attempt,
                    )
                }
            } catch (sslErr: SSLException) {
                if (GsbPortalParser.isCertificateVerificationError(sslErr)) {
                    val detail = lastSslErrorDetail.ifBlank {
                        GsbTrustManager.formatDiagnostic(sslErr, strictTrustManager.lastRejectedCertSummary)
                    }
                    return@withContext LoginResult(
                        outcome = LoginOutcome.SSL_ERROR,
                        message = "Portal SSL sertifikası doğrulanamadı (sahte ağ veya yanlış cihaz saati olabilir). Güvenlik için şifreniz gönderilmedi.",
                        attempts = attempt,
                        sslErrorDetail = detail,
                    )
                }
                consecutiveGetTimeouts++
                log("warn", "Deneme $attempt/$totalAttempts: TLS el sıkışması yoğunluk nedeniyle koptu, yeniden deneniyor…")
            } catch (_: java.net.SocketTimeoutException) {
                consecutiveGetTimeouts++
                log("warn", "Deneme $attempt/$totalAttempts: Portal yoğun (zaman aşımı).")
            } catch (e: Exception) {
                log("warn", "Deneme $attempt/$totalAttempts: Ağ hatası (${e::class.java.simpleName}).")
            }

            if (attempt < totalAttempts) {
                val baseMs = min(350.0 * 1.35.pow(attempt - 1), 2400.0).toLong()
                delay(baseMs + Random.nextLong(50L, 280L))
            }
        }

        LoginResult(
            outcome = LoginOutcome.UNREACHABLE,
            message = "$totalAttempts denemede GSB portalından giriş onayı alınamadı.",
            attempts = totalAttempts,
        )
    }

    suspend fun completeKickAndLogin(
        pending: PendingKickContext,
        allowInsecureSsl: Boolean = false,
        progressCb: ((String) -> Unit)? = null,
    ): LoginResult {
        progressCb?.invoke("Diğer cihazın oturumu sonlandırılıyor…")
        if (System.currentTimeMillis() - pending.createdAtMs > 90_000L) {
            return login(
                tc = pending.tc,
                password = pending.password,
                otherDevicePolicy = OtherDevicePolicy.AUTO,
                maxRetries = 4,
                allowInsecureSsl = allowInsecureSsl,
                progressCb = progressCb,
            )
        }

        val (ok, _) = executeKick(pending, allowInsecureSsl = allowInsecureSsl)
        if (!ok) {
            return login(
                tc = pending.tc,
                password = pending.password,
                otherDevicePolicy = OtherDevicePolicy.AUTO,
                maxRetries = 4,
                allowInsecureSsl = allowInsecureSsl,
                progressCb = progressCb,
            )
        }

        progressCb?.invoke("Eski oturum kapatıldı, giriş tamamlanıyor…")
        delay(1400L)
        val res = login(
            tc = pending.tc,
            password = pending.password,
            otherDevicePolicy = OtherDevicePolicy.AUTO,
            maxRetries = 4,
            allowInsecureSsl = allowInsecureSsl,
            progressCb = progressCb,
        )
        return if (res.outcome == LoginOutcome.CONNECTED || res.outcome == LoginOutcome.ALREADY_CONNECTED) {
            res.copy(
                kickedOtherDevice = true,
                message = "Diğer cihaz çıkarıldı ve GSB Wi-Fi bağlantısı kuruldu!",
            )
        } else {
            res
        }
    }

    suspend fun endSession(timeoutSec: Long = 8L, allowInsecureSsl: Boolean = false): Pair<Boolean, String> = withContext(Dispatchers.IO) {
        val jar = MemoryCookieJar()
        try {
            val req = baseHeaders(Request.Builder().url(GsbPortalParser.INDEX_URL)).get().build()
            val resp = executeSafe(jar, req, timeoutSec, timeoutSec, followRedirects = true, allowInsecureSsl = allowInsecureSsl)
            if (GsbPortalParser.pageHasLoginForm(resp.body)) {
                return@withContext true to "Aktif bir GSB oturumu zaten yok."
            }
            val params = GsbPortalParser.findEndSessionParams(resp.body)
                ?: return@withContext false to "Oturum sonlandırma formu sayfada bulunamadı."

            val form = FormBody.Builder()
                .add("javax.faces.partial.ajax", "true")
                .add("javax.faces.source", params.sourceId)
                .add("javax.faces.partial.execute", "@all")
                .add("javax.faces.ViewState", params.viewState)
                .add(params.formName, params.formName)
                .add(params.sourceId, params.sourceId)
                .build()

            val postReq = baseHeaders(Request.Builder().url(params.actionUrl))
                .post(form)
                .header("Accept", "text/xml, application/xml, */*; q=0.01")
                .header("Faces-Request", "partial/ajax")
                .header("X-Requested-With", "XMLHttpRequest")
                .header("Referer", GsbPortalParser.INDEX_URL)
                .header("Origin", GsbPortalParser.BASE_URL)
                .build()

            val postResp = executeSafe(jar, postReq, timeoutSec, timeoutSec, followRedirects = false, allowInsecureSsl = allowInsecureSsl)
            val low = postResp.body.lowercase(Locale.ROOT)
            if (postResp.code in 300..399 || (postResp.code == 200 && "<partial-response" in low && "<error" !in low)) {
                log("ok", "GSB Wi-Fi oturumu güvenli şekilde sonlandırıldı.")
                true to "Oturum başarıyla sonlandırıldı."
            } else {
                false to "Oturum sonlandırma beklenmeyen yanıt döndürdü (HTTP ${postResp.code})."
            }
        } catch (e: Exception) {
            false to "Oturum sonlandırma hatası: ${e::class.java.simpleName}"
        }
    }
}
