package com.gsbpulse.android.portal

import com.gsbpulse.android.data.PendingKickContext
import com.gsbpulse.android.data.PortalStatus
import com.gsbpulse.android.data.QuotaPackage
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.net.URI
import java.util.Locale
import kotlin.math.max

/**
 * Pure JVM Kotlin parser for GSB Wi-Fi (wifi.gsb.gov.tr v4.0.5) XHTML/PrimeFaces pages.
 * Faithful port of desktop core/portal.py — supports both Turkish and English portal locales.
 */
object GsbPortalParser {
    const val BASE_URL = "https://wifi.gsb.gov.tr"
    const val LOGIN_PAGE_URL = "$BASE_URL/login.html"
    const val LOGIN_POST_URL = "$BASE_URL/j_spring_security_check"
    const val INDEX_URL = "$BASE_URL/index.html"

    private val XML_DECL_RE = Regex("""^\s*<\?xml[^>]*\?>""", RegexOption.IGNORE_CASE)
    private val VIEW_STATE_RE = Regex(
        """name=["']javax\.faces\.ViewState["'][^>]*value=["']([^"']+)["']""",
        RegexOption.IGNORE_CASE,
    )
    private val VIEW_STATE_ALT_RE = Regex(
        """value=["']([^"']+)["'][^>]*name=["']javax\.faces\.ViewState["']""",
        RegexOption.IGNORE_CASE,
    )
    private val PRIMEFACES_AB_RE = Regex(
        """PrimeFaces\.ab\(\{[^}]*?s\s*:\s*["']([^"']+)["']""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val REDIRECT_XML_RE = Regex("""<redirect\s+url="([^"]+)"""", RegexOption.IGNORE_CASE)
    private val SCRIPT_TAG_RE = Regex("""<script[^>]*>.*?</script>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val HEAD_TAG_RE = Regex("""<head[^>]*>.*?</head>""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val VERSION_RE = Regex("""^\d+\.\d+\.\d+""")
    private val MB_SUFFIX_RE = Regex("""\s*mb\s*$""", RegexOption.IGNORE_CASE)
    private val GB_SUFFIX_RE = Regex("""\s*gb\s*$""", RegexOption.IGNORE_CASE)
    private val HMS_RE = Regex("""\b(\d{1,3}):(\d{2})(?::(\d{2}))?\b""")

    private val CAPTCHA_MARKERS = listOf(
        "captcha",
        "recaptcha",
        "doğrulama kodu",
        "dogrulama kodu",
        "güvenlik kodu",
        "guvenlik kodu",
        "tek kullanımlık şifre",
    )

    private val SURVEY_PHRASES = listOf(
        "anketi tamamla",
        "ankete katıl",
        "ankete katil",
        "memnuniyet anketi",
        "değerlendirme anketi",
        "degerlendirme anketi",
        "zorunlu anket",
        "anket formu",
        "soruları yanıtla",
        "sorulari yanitla",
    )

    val INVALID_CRED_MARKERS = listOf(
        "kullanıcı adı veya şifre hatalı",
        "kullanici adi veya sifre hatali",
        "invalid username or password",
        "bad credentials",
        "hatalı şifre",
        "hatali sifre",
        "kimlik doğrulama başarısız",
        "login_error",
    )

    private val KICK_BUTTON_LABELS = listOf(
        "sonlandır",
        "sonlandir",
        "durdur",
        "end session",
        "terminate",
        "disconnect",
        "servisi durdur",
        "oturumu sonlandır",
        "oturumu sonlandir",
    )

    fun cleanText(raw: String?): String {
        if (raw.isNullOrEmpty()) return ""
        return raw.replace('\u00A0', ' ').trim().replace(Regex("""\s+"""), " ")
    }

    private fun normalizeLabel(raw: String?): String =
        cleanText(raw)
            .lowercase(Locale.ROOT)
            .replace("\u0307", "") // Fix Turkish uppercase İ -> i + combining dot above
            .trimEnd(':')
            .trim()

    fun parseNumber(raw: String?): Double? {
        var s = cleanText(raw)
        val isGb = GB_SUFFIX_RE.containsMatchIn(s)
        s = GB_SUFFIX_RE.replace(s, "")
        s = MB_SUFFIX_RE.replace(s, "").replace(" ", "").trim()
        if (s.isEmpty()) return null
        if (',' in s && '.' in s) {
            s = if (s.lastIndexOf(',') > s.lastIndexOf('.')) {
                s.replace(".", "").replace(',', '.')
            } else {
                s.replace(",", "")
            }
        } else if (',' in s) {
            s = s.replace(',', '.')
        }
        val v = s.toDoubleOrNull() ?: return null
        if (v < 0.0) return null
        return if (isGb) v * 1024.0 else v
    }

    fun parseDurationSeconds(raw: String?): Int {
        val text = cleanText(raw).lowercase(Locale.ROOT).replace("\u0307", "")
        if (text.isEmpty()) return 0
        val isTurkish = listOf("gün", "gun", "gn", "saat", "sa", "dk", "dakika", "sn", "saniye")
            .any { it in text }

        var days = 0
        var hours = 0
        var mins = 0
        var secs = 0

        Regex("""(\d+)\s*(?:days?|gün|gun|gn\b|d\b)""").find(text)?.let {
            days = it.groupValues[1].toIntOrNull() ?: 0
        }
        if (isTurkish) {
            Regex("""(\d+)\s*(?:saat|sa\b|s\b)""").find(text)?.let {
                hours = it.groupValues[1].toIntOrNull() ?: 0
            }
            Regex("""(\d+)\s*(?:dakika|dk\b)""").find(text)?.let {
                mins = it.groupValues[1].toIntOrNull() ?: 0
            }
            Regex("""(\d+)\s*(?:saniye|sn\b)""").find(text)?.let {
                secs = it.groupValues[1].toIntOrNull() ?: 0
            }
        } else {
            Regex("""(\d+)\s*(?:hours?|hr\b|h\b)""").find(text)?.let {
                hours = it.groupValues[1].toIntOrNull() ?: 0
            }
            Regex("""(\d+)\s*(?:mins?|minutes?|m\b)""").find(text)?.let {
                mins = it.groupValues[1].toIntOrNull() ?: 0
            }
            Regex("""(\d+)\s*(?:secs?|seconds?|s\b)""").find(text)?.let {
                secs = it.groupValues[1].toIntOrNull() ?: 0
            }
        }
        val total = days * 86400 + hours * 3600 + mins * 60 + secs
        if (total > 0) return total

        // Fallback for HH:MM:SS or MM:SS clock-style session timers
        HMS_RE.find(text)?.let { m ->
            val p1 = m.groupValues[1].toIntOrNull() ?: 0
            val p2 = m.groupValues[2].toIntOrNull() ?: 0
            val p3Str = m.groupValues[3]
            return if (p3Str.isNotEmpty()) {
                p1 * 3600 + p2 * 60 + (p3Str.toIntOrNull() ?: 0)
            } else {
                p1 * 60 + p2
            }
        }
        return 0
    }

    private fun parseHtmlDoc(pageHtml: String): Document {
        val cleaned = XML_DECL_RE.replaceFirst(pageHtml, "")
        return Jsoup.parse(cleaned, BASE_URL)
    }

    fun extractViewState(pageHtml: String): String {
        val m = VIEW_STATE_RE.find(pageHtml) ?: VIEW_STATE_ALT_RE.find(pageHtml) ?: return ""
        return org.jsoup.parser.Parser.unescapeEntities(m.groupValues[1], false)
    }

    fun extractXmlRedirect(xmlBody: String): String? {
        val m = REDIRECT_XML_RE.find(xmlBody) ?: return null
        return org.jsoup.parser.Parser.unescapeEntities(m.groupValues[1], false)
    }

    fun isCertificateVerificationError(error: Throwable?): Boolean {
        var cur: Throwable? = error
        var depth = 0
        while (cur != null && depth < 12) {
            if (cur is javax.net.ssl.SSLPeerUnverifiedException ||
                cur is java.security.cert.CertificateException ||
                cur is java.security.cert.CertPathValidatorException ||
                cur is java.security.cert.CertPathBuilderException
            ) {
                return true
            }
            val msg = cur.message?.lowercase(Locale.ROOT).orEmpty()
            if ("trust anchor" in msg ||
                "certpathvalidatorexception" in msg ||
                "certificate not valid" in msg ||
                "hostname" in msg && "not verified" in msg
            ) {
                return true
            }
            cur = cur.cause
            depth++
        }
        return false
    }

    fun isSameHost(urlA: String, urlB: String = BASE_URL): Boolean {
        return try {
            val a = URI(urlA)
            val b = URI(urlB)
            a.scheme.equals("https", ignoreCase = true) &&
                !a.host.isNullOrBlank() &&
                a.host.equals(b.host, ignoreCase = true)
        } catch (_: Exception) {
            false
        }
    }

    fun resolveUrl(path: String?): String {
        val clean = org.jsoup.parser.Parser.unescapeEntities(path ?: "/", false)
        return try {
            URI("$BASE_URL/").resolve(clean).toString()
        } catch (_: Exception) {
            "$BASE_URL/"
        }
    }

    fun pageHasLoginForm(pageHtml: String): Boolean {
        val low = pageHtml.lowercase(Locale.ROOT)
        return "j_spring_security_check" in low ||
            """name="j_username"""" in low ||
            """name='j_username'""" in low
    }

    fun pageHasCaptcha(pageHtml: String): Boolean {
        val low = pageHtml.lowercase(Locale.ROOT)
        val noScripts = SCRIPT_TAG_RE.replace(low, " ")
        val cleaned = HEAD_TAG_RE.replace(noScripts, " ")
        return CAPTCHA_MARKERS.any { it in cleaned }
    }

    /**
     * Detects mandatory GSB survey interstitials without false positives on authenticated
     * index.html announcements (e.g., myinfoDuyuru mentioning "anket").
     */
    fun pageHasSurvey(pageHtml: String, location: String = ""): Boolean {
        if (pageHtml.isBlank() && location.isBlank()) return false
        val lowRaw = pageHtml.lowercase(Locale.ROOT)
        if (pageHasLoginForm(pageHtml) || looksLikeMaxDevice(pageHtml, location) || pageHasCaptcha(pageHtml)) {
            return false
        }
        if ("mainpanel:kota" in lowRaw || "servisupdateform" in lowRaw) {
            return false
        }
        if (location.isNotBlank()) {
            val path = runCatching { URI(location).path?.lowercase(Locale.ROOT).orEmpty() }.getOrDefault("")
            if ("anket" in path || "survey" in path) {
                return true
            }
        }
        val noScripts = SCRIPT_TAG_RE.replace(lowRaw, " ")
        val cleaned = HEAD_TAG_RE.replace(noScripts, " ").replace("\u0307", "")
        if ("<form" !in cleaned) return false
        if (SURVEY_PHRASES.any { it in cleaned }) return true
        return "anket" in cleaned && listOf("gönder", "gonder", "kaydet", "tamamla", "oyla", "devam").any { it in cleaned }
    }

    fun looksLikeMaxDevice(pageHtml: String, location: String = ""): Boolean {
        val locLow = location.lowercase(Locale.ROOT)
        if ("maksimumcihazhakkidolu" in locLow || "maxdevice" in locLow) return true
        val low = pageHtml.lowercase(Locale.ROOT)
        return "maksimumcihazhakkidolu" in low ||
            "maksimum cihaz hakkı dolu" in low ||
            "maksimum cihaz hakki dolu" in low ||
            "maksimum giriş sayısına ulaştınız" in low ||
            "maksimum giris sayisina ulastiniz" in low ||
            "maximum device" in low ||
            "maximum number of" in low
    }

    fun parseIndexPage(pageHtml: String): PortalStatus {
        if (pageHtml.isBlank() || pageHasLoginForm(pageHtml)) {
            return PortalStatus(reachable = true, authenticated = false)
        }
        val doc = try {
            parseHtmlDoc(pageHtml)
        } catch (e: Exception) {
            return PortalStatus(reachable = true, authenticated = false, error = "HTML ayrıştırma hatası: ${e.message}")
        }

        val hasKota = doc.getElementById("mainPanel:kota") != null ||
            doc.getElementById("servisUpdateForm") != null
        if (!hasKota) {
            return PortalStatus(reachable = true, authenticated = false)
        }

        // Owner name
        var ownerName = ""
        for (span in doc.select("span.myinfo")) {
            val cls = span.className()
            if ("myinfosmall" in cls || "myinfoDuyuru" in cls) continue
            val txt = cleanText(span.text())
            val low = txt.lowercase(Locale.ROOT)
            if (txt.isNotEmpty() && !low.startsWith("welcome") && !low.startsWith("hoş")) {
                ownerName = txt
                break
            }
        }

        // Portal version
        var portalVersion = ""
        for (span in doc.select("span.myinfosmall")) {
            val txt = cleanText(span.text())
            if (VERSION_RE.containsMatchIn(txt)) {
                portalVersion = txt
                break
            }
        }

        // Extract all <td> cells in document order (handles TR + EN GSB layouts reliably)
        val cells = doc.select("td").map { cleanText(it.text()) }
        var sessionTimeText = ""
        var loginTime = ""
        val packages = mutableListOf<QuotaPackage>()

        var curType: String? = null
        var curTotal: Double? = null
        var curRemaining: Double? = null
        var curStart = ""
        var curEnd = ""
        var curRemTime = ""

        fun flush() {
            val total = curTotal
            val rem = curRemaining
            if (curType != null && total != null && rem != null) {
                val used = max(0.0, total - rem)
                val pctRem = if (total > 0.0) (rem / total * 100.0).coerceIn(0.0, 100.0) else 0.0
                val pctUsed = (100.0 - pctRem).coerceIn(0.0, 100.0)
                val remSecs = parseDurationSeconds(curRemTime)
                val remDays = if (remSecs > 0) remSecs / 86400.0 else null
                val daily = if (remDays != null && remDays > 0.0) rem / max(remDays, 0.25) else null
                packages.add(
                    QuotaPackage(
                        packageType = curType ?: "Genel",
                        totalMb = total,
                        remainingMb = rem,
                        usedMb = used,
                        percentRemaining = pctRem,
                        percentUsed = pctUsed,
                        startDate = curStart,
                        endDate = curEnd,
                        remainingTime = curRemTime,
                        remainingDays = remDays,
                        dailyBudgetMb = daily,
                    )
                )
            }
            curType = null
            curTotal = null
            curRemaining = null
            curStart = ""
            curEnd = ""
            curRemTime = ""
        }

        for (i in cells.indices) {
            val label = normalizeLabel(cells[i])
            val value = if (i + 1 < cells.size) cells[i + 1] else ""

            when (label) {
                "session time", "oturum süresi", "oturum suresi" -> sessionTimeText = value
                "login time", "login zamanı", "login zamani", "giriş zamanı", "giris zamani", "giriş saati" -> loginTime = value
                "package type", "paket tipi", "kota tipi", "paket adı", "paket adi", "tarife" -> {
                    flush()
                    curType = value.ifEmpty { "Genel" }
                }
                "total quota (mb)", "total quota (gb)", "total quota", "toplam kota (mb)", "toplam kota (gb)", "toplam kota" -> {
                    if (curType == null) curType = "Genel"
                    parseNumber(value)?.let { curTotal = it }
                }
                "total remaining quota (mb)", "total remaining quota (gb)", "total remaining quota",
                "remaining quota (mb)", "remaining quota (gb)", "remaining quota",
                "toplam kalan kota (mb)", "toplam kalan kota (gb)", "toplam kalan kota",
                "kalan kota (mb)", "kalan kota (gb)", "kalan kota" -> {
                    if (curType == null) curType = "Genel"
                    parseNumber(value)?.let { curRemaining = it }
                }
                "start date", "başlangıç tarihi", "baslangic tarihi" -> {
                    if (curType != null) curStart = value
                }
                "expiration date", "end date", "sona erme tarihi", "son erme tarihi", "bitiş tarihi", "bitis tarihi" -> {
                    if (curType != null) curEnd = value
                }
                "remaining quota time", "remaining time", "kalan kota zamanı", "kalan kota zamani", "kalan süre", "kalan sure" -> {
                    if (curType != null) curRemTime = value
                }
            }
        }
        flush()

        return PortalStatus(
            reachable = true,
            authenticated = true,
            ownerName = ownerName,
            sessionTimeText = sessionTimeText,
            sessionSeconds = parseDurationSeconds(sessionTimeText),
            loginTime = loginTime,
            portalVersion = portalVersion,
            packages = packages,
        )
    }

    fun parseMaxDeviceForm(
        cookies: Map<String, String>,
        pageHtml: String,
        refererUrl: String,
        tc: String = "",
        password: String = "",
    ): PendingKickContext? {
        var viewState = extractViewState(pageHtml)
        val doc = try {
            parseHtmlDoc(pageHtml)
        } catch (_: Exception) {
            return null
        }

        var targetForm: org.jsoup.nodes.Element? = null
        var targetBtn: org.jsoup.nodes.Element? = null

        for (form in doc.select("form")) {
            val action = form.attr("action").lowercase(Locale.ROOT)
            val id = form.attr("id").lowercase(Locale.ROOT)
            if ("locale" in action || "locale" in id) continue
            for (btn in form.select("button, input[type=submit]")) {
                val btnText = cleanText(btn.text().ifBlank { btn.attr("value") }).lowercase(Locale.ROOT)
                if (KICK_BUTTON_LABELS.any { it in btnText }) {
                    targetForm = form
                    targetBtn = btn
                    break
                }
            }
            if (targetForm != null) break
        }

        if (targetForm == null) {
            for (form in doc.select("form")) {
                val action = form.attr("action").lowercase(Locale.ROOT)
                if ("maksimumcihaz" in action || "maxdevice" in action) {
                    targetForm = form
                    targetBtn = form.selectFirst("button")
                    break
                }
            }
        }
        val form = targetForm ?: return null

        val actionUrl = resolveUrl(form.attr("action").ifBlank { "/maksimumCihazHakkiDolu.html" })
        if (!isSameHost(actionUrl)) return null

        val formName = form.attr("name").ifBlank { form.attr("id") }
        var sourceId = ""
        var buttonName = ""

        if (targetBtn != null) {
            sourceId = targetBtn.attr("id")
            buttonName = targetBtn.attr("name").ifBlank { sourceId }
            if (sourceId.isBlank()) {
                val onclick = targetBtn.attr("onclick")
                PRIMEFACES_AB_RE.find(onclick)?.let { sourceId = it.groupValues[1] }
            }
        }
        if (sourceId.isBlank()) {
            PRIMEFACES_AB_RE.find(form.outerHtml())?.let { sourceId = it.groupValues[1] }
        }
        if (sourceId.isBlank()) return null

        val hiddenInputs = mutableMapOf<String, String>()
        for (inp in form.select("input[type=hidden]")) {
            val nm = inp.attr("name")
            if (nm.isNotBlank()) hiddenInputs[nm] = inp.attr("value")
        }
        if (viewState.isBlank()) {
            viewState = hiddenInputs["javax.faces.ViewState"] ?: ""
        }

        val summaryParts = mutableListOf<String>()
        for (row in doc.select("table tr")) {
            val rowTxt = cleanText(row.text())
            val low = rowTxt.lowercase(Locale.ROOT)
            if (rowTxt.isNotEmpty() && rowTxt.length < 160 &&
                listOf("ip", "mac", "cihaz", "device", "oturum", "giriş", "202", ":").any { it in low } &&
                listOf("sonlandır", "sonlandir", "end session").none { it in low }
            ) {
                summaryParts.add(rowTxt)
            }
        }
        val summary = if (summaryParts.isNotEmpty()) {
            summaryParts.take(3).joinToString(" • ")
        } else {
            "Hesabınızda şu anda başka bir cihazda aktif oturum bulunuyor."
        }

        return PendingKickContext(
            cookies = cookies,
            actionUrl = actionUrl,
            refererUrl = refererUrl,
            formName = formName,
            sourceId = sourceId,
            buttonName = buttonName.ifBlank { sourceId },
            viewState = viewState,
            hiddenInputs = hiddenInputs,
            deviceSummary = summary,
            tc = tc,
            password = password,
        )
    }

    data class EndSessionParams(
        val actionUrl: String,
        val formName: String,
        val sourceId: String,
        val viewState: String,
    )

    fun findEndSessionParams(pageHtml: String): EndSessionParams? {
        val viewState = extractViewState(pageHtml)
        if (viewState.isBlank()) return null
        val doc = try {
            parseHtmlDoc(pageHtml)
        } catch (_: Exception) {
            return null
        }

        val form = doc.selectFirst("form#servisUpdateForm, form[name=servisUpdateForm]") ?: return null
        val actionUrl = resolveUrl(form.attr("action").ifBlank { "/index.html" })
        if (!isSameHost(actionUrl)) return null
        val formName = form.attr("name").ifBlank { form.attr("id").ifBlank { "servisUpdateForm" } }

        var sourceId = ""
        for (btn in form.select("button")) {
            val txt = cleanText(btn.text()).lowercase(Locale.ROOT)
            val bid = btn.attr("id")
            if (listOf("end session", "oturumu sonlandır", "oturumu sonlandir", "çıkış", "cikis", "logout").any { it in txt }) {
                sourceId = bid
                break
            }
        }
        if (sourceId.isBlank()) {
            for (btn in form.select("button")) {
                if (btn.attr("id") == "servisUpdateForm:j_idt127") {
                    sourceId = "servisUpdateForm:j_idt127"
                    break
                }
            }
        }
        if (sourceId.isBlank()) return null
        return EndSessionParams(actionUrl, formName, sourceId, viewState)
    }
}
