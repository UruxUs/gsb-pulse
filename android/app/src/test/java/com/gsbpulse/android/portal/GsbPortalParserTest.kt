package com.gsbpulse.android.portal

import com.gsbpulse.android.data.maskTc
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GsbPortalParserTest {

    private val sampleTurkishIndexHtml = """
        <?xml version='1.0' encoding='UTF-8' ?>
        <!DOCTYPE html>
        <html>
        <head><script src="/javax.faces.resource/captcha.js"></script></head>
        <body>
          <span class="myinfo">ÖRNEK ÖĞRENCİ</span>
          <span class="myinfosmall">4.0.5</span>
          <form id="servisUpdateForm" name="servisUpdateForm" action="/index.html">
            <input type="hidden" name="javax.faces.ViewState" value="VS_12345" />
            <button id="servisUpdateForm:j_idt127">Oturumu Sonlandır</button>
          </form>
          <div id="mainPanel:kota">
            <table>
              <tr><td>Oturum Süresi:</td><td>0 gn 1 sa 25 dk 20 sn</td></tr>
              <tr><td>Login Zamanı:</td><td>16/12/2026 00:15:10</td></tr>
              <tr><td>Paket Tipi</td><td>Toplam</td></tr>
              <tr><td>Toplam Kota (MB)</td><td>32768</td></tr>
              <tr><td>Toplam Kalan Kota (MB)</td><td>21.450,50</td></tr>
              <tr><td>Kalan Kota Zamanı</td><td>15 gn 22 sa 10 dk</td></tr>
              <tr><td>Paket Tipi</td><td>Sosyal Medya</td></tr>
              <tr><td>Toplam Kota (MB)</td><td>5120</td></tr>
              <tr><td>Toplam Kalan Kota (MB)</td><td>4410.2</td></tr>
            </table>
          </div>
        </body>
        </html>
    """.trimIndent()

    private val sampleMaxDeviceHtml = """
        <?xml version='1.0' encoding='UTF-8' ?>
        <html><body>
          <p>Maksimum Cihaz Hakkı Dolu</p>
          <table><tr><td>Aktif Cihaz IP: 10.20.30.40</td></tr></table>
          <form id="maxForm" name="maxForm" action="/maksimumCihazHakkiDolu.html">
            <input type="hidden" name="javax.faces.ViewState" value="VS_KICK_99" />
            <button id="maxForm:btnKill" name="maxForm:btnKill">Oturumu Sonlandır</button>
          </form>
        </body></html>
    """.trimIndent()

    @Test
    fun parsesTurkishIndexQuotaAndSession() {
        val st = GsbPortalParser.parseIndexPage(sampleTurkishIndexHtml)
        assertTrue(st.reachable)
        assertTrue(st.authenticated)
        assertEquals("ÖRNEK ÖĞRENCİ", st.ownerName)
        assertEquals("4.0.5", st.portalVersion)
        assertEquals("16/12/2026 00:15:10", st.loginTime)
        assertEquals(5120, st.sessionSeconds)
        assertEquals(2, st.packages.size)

        val prim = st.primaryPackage
        assertNotNull(prim)
        assertEquals(32768.0, prim!!.totalMb, 0.01)
        assertEquals(21450.5, prim.remainingMb, 0.01)
        assertNotNull(prim.dailyBudgetMb)

        val soc = st.socialPackage
        assertNotNull(soc)
        assertEquals(4410.2, soc!!.remainingMb, 0.01)
    }

    @Test
    fun parsesDurationBothTurkishAndEnglish() {
        assertEquals(15 * 86400 + 22 * 3600 + 10 * 60, GsbPortalParser.parseDurationSeconds("15 gn 22 sa 10 dk"))
        assertEquals(2 * 3600 + 15 * 60 + 40, GsbPortalParser.parseDurationSeconds("0 Day 2 h 15 m 40 s"))
        assertEquals(1 * 3600 + 2 * 60 + 3, GsbPortalParser.parseDurationSeconds("01:02:03"))
        assertEquals(12 * 60 + 34, GsbPortalParser.parseDurationSeconds("12:34"))
    }

    @Test
    fun parsesQuotaWithoutPackageTypeHeaderAndHandlesTurkishCapitalIAndGb() {
        val html = """
            <html><body>
              <div id="mainPanel:kota">
                <table>
                  <tr><td>OTURUM SÜRESİ:</td><td>00:15:30</td></tr>
                  <tr><td>Toplam Kota (GB)</td><td>32 GB</td></tr>
                  <tr><td>Kalan Kota (MB)</td><td>12 288 MB</td></tr>
                </table>
              </div>
            </body></html>
        """.trimIndent()
        val st = GsbPortalParser.parseIndexPage(html)
        assertTrue(st.authenticated)
        assertEquals(930, st.sessionSeconds)
        assertEquals(1, st.packages.size)
        assertEquals(32768.0, st.packages[0].totalMb, 0.01)
        assertEquals(12288.0, st.packages[0].remainingMb, 0.01)
    }

    @Test
    fun ignoresUnusedCaptchaScriptTagButDetectsBodyCaptcha() {
        assertFalse(GsbPortalParser.pageHasCaptcha(sampleTurkishIndexHtml))
        assertTrue(GsbPortalParser.pageHasCaptcha("<html><body>Lütfen doğrulama kodu giriniz</body></html>"))
    }

    @Test
    fun parsesMaxDeviceKickForm() {
        assertTrue(GsbPortalParser.looksLikeMaxDevice(sampleMaxDeviceHtml))
        val ctx = GsbPortalParser.parseMaxDeviceForm(
            cookies = mapOf("JSESSIONID" to "ABC"),
            pageHtml = sampleMaxDeviceHtml,
            refererUrl = "https://wifi.gsb.gov.tr/maksimumCihazHakkiDolu.html",
        )
        assertNotNull(ctx)
        assertEquals("VS_KICK_99", ctx!!.viewState)
        assertEquals("maxForm:btnKill", ctx.sourceId)
        assertTrue(ctx.deviceSummary.contains("10.20.30.40"))
    }

    @Test
    fun findsEndSessionParams() {
        val params = GsbPortalParser.findEndSessionParams(sampleTurkishIndexHtml)
        assertNotNull(params)
        assertEquals("servisUpdateForm:j_idt127", params!!.sourceId)
        assertEquals("VS_12345", params.viewState)
    }

    @Test
    fun enforcesStrictHostPinningAndTcMasking() {
        assertTrue(GsbPortalParser.isSameHost("https://wifi.gsb.gov.tr/login.html"))
        assertFalse(GsbPortalParser.isSameHost("http://wifi.gsb.gov.tr/login.html"))
        assertFalse(GsbPortalParser.isSameHost("https://evil.example.com/login.html"))
        assertEquals("123******01", maskTc("12345678901"))
    }

    @Test
    fun distinguishesRealCertErrorsFromTransientHandshakeDrops() {
        val certErr = javax.net.ssl.SSLHandshakeException("Chain validation failed").apply {
            initCause(java.security.cert.CertPathValidatorException("Trust anchor for certification path not found"))
        }
        val peerErr = javax.net.ssl.SSLPeerUnverifiedException("Hostname wifi.gsb.gov.tr not verified")
        val resetErr = javax.net.ssl.SSLHandshakeException("Connection reset by peer").apply {
            initCause(java.net.SocketException("Connection reset"))
        }
        val eofErr = javax.net.ssl.SSLException("Read error: EOF").apply {
            initCause(java.io.EOFException("Unexpected EOF"))
        }

        assertTrue(GsbPortalParser.isCertificateVerificationError(certErr))
        assertTrue(GsbPortalParser.isCertificateVerificationError(peerErr))
        assertFalse(GsbPortalParser.isCertificateVerificationError(resetErr))
        assertFalse(GsbPortalParser.isCertificateVerificationError(eofErr))
    }

    @Test
    fun loadsAllMozillaRootsAndValidatesGsbChainEvenWhenPlatformRejects() {
        val rootsFile = java.io.File("src/main/res/raw/mozilla_roots.pem")
        val interFile = java.io.File("src/main/res/raw/gsb_intermediates.pem")
        assertTrue("mozilla_roots.pem missing at ${rootsFile.absolutePath}", rootsFile.exists())
        assertTrue("gsb_intermediates.pem missing at ${interFile.absolutePath}", interFile.exists())

        val rejectingPlatformTm = object : javax.net.ssl.X509TrustManager {
            override fun checkClientTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) {
                throw java.security.cert.CertificateException("Simulated old Android OS")
            }
            override fun checkServerTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) {
                throw java.security.cert.CertificateException("Simulated old Android OS missing modern root CA")
            }
            override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = emptyArray()
        }

        val tm = rootsFile.inputStream().use { rs ->
            interFile.inputStream().use { isStream ->
                GsbTrustManager.fromPemStreams(rs, isStream, platformOverride = rejectingPlatformTm)
            }
        }

        assertTrue("Expected >= 140 Mozilla roots, got ${tm.loadedMozillaRootCount}", tm.loadedMozillaRootCount >= 140)
        assertEquals(2, tm.loadedIntermediateHintCount)

        val issuerNames = tm.acceptedIssuers.map { it.subjectX500Principal.name }
        assertTrue(issuerNames.any { "SSL.com TLS RSA Root CA 2022" in it })
        assertTrue(issuerNames.any { "TUBITAK Kamu SM" in it })

        // Validate real E-Tugra intermediate chain (full AND incomplete missing-intermediate chain)
        val interCerts = GsbTrustManager.parsePemCertificates(interFile.readText(Charsets.UTF_8))
        assertEquals(2, interCerts.size)

        // Full chain: [E-Tugra SubCA 2, E-Tugra CA 2] -> anchored to SSL.com TLS RSA Root CA 2022
        tm.checkServerTrusted(arrayOf(interCerts[0], interCerts[1]), "ECDHE_RSA")

        // Incomplete chain (missing intermediate CA 2): PKIX must complete via bundled hints
        tm.checkServerTrusted(arrayOf(interCerts[0]), "ECDHE_RSA")

        // Negative security test: strict rejection when root is NOT trusted (MITM / rogue CA simulation)
        val onlyIsrgPem = GsbTrustManager.parsePemCertificates(rootsFile.readText(Charsets.UTF_8))
            .first { "ISRG Root X1" in it.subjectX500Principal.name }
        val isrgOnlyStream = java.io.ByteArrayInputStream(
            ("-----BEGIN CERTIFICATE-----\n" +
                java.util.Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(onlyIsrgPem.encoded) +
                "\n-----END CERTIFICATE-----\n").toByteArray(Charsets.US_ASCII)
        )
        val restrictedTm = GsbTrustManager.fromPemStreams(
            rootPemStream = isrgOnlyStream,
            intermediatePemStream = null,
            platformOverride = rejectingPlatformTm,
        )
        var rejected = false
        try {
            restrictedTm.checkServerTrusted(arrayOf(interCerts[0], interCerts[1]), "ECDHE_RSA")
        } catch (e: java.security.cert.CertificateException) {
            rejected = true
            val diag = GsbTrustManager.formatDiagnostic(e, restrictedTm.lastRejectedCertSummary)
            assertTrue(diag.contains("E-Tugra"))
        }
        assertTrue("Expected untrusted chain to be strictly rejected", rejected)
    }

    @Test
    fun notificationOnlyAllowedOnConfirmedGsbNetwork() {
        val noWifi = com.gsbpulse.android.engine.PulseUiState(
            wifi = com.gsbpulse.android.data.WifiInfoState(connected = false),
        )
        val homeWifi = com.gsbpulse.android.engine.PulseUiState(
            wifi = com.gsbpulse.android.data.WifiInfoState(connected = true, ssid = "EvWiFi", isGsbNetwork = false),
            internet = com.gsbpulse.android.data.InternetProbe(online = true, captivePortal = false),
            portal = com.gsbpulse.android.data.PortalStatus(reachable = false, authenticated = false),
        )
        val gsbWifi = com.gsbpulse.android.engine.PulseUiState(
            wifi = com.gsbpulse.android.data.WifiInfoState(connected = true, ssid = "GSBWIFI", isGsbNetwork = true),
        )
        val gsbAuthNoSsid = com.gsbpulse.android.engine.PulseUiState(
            wifi = com.gsbpulse.android.data.WifiInfoState(connected = true, ssid = "", isGsbNetwork = false),
            portal = com.gsbpulse.android.data.PortalStatus(reachable = true, authenticated = true),
        )

        assertFalse(com.gsbpulse.android.service.QuotaNotificationHelper.isConfirmedGsbContext(noWifi))
        assertFalse(com.gsbpulse.android.service.QuotaNotificationHelper.isConfirmedGsbContext(homeWifi))
        assertTrue(com.gsbpulse.android.service.QuotaNotificationHelper.isConfirmedGsbContext(gsbWifi))
        assertTrue(com.gsbpulse.android.service.QuotaNotificationHelper.isConfirmedGsbContext(gsbAuthNoSsid))
    }

    @Test
    fun autoPilotNeverReconnectsWhenOnlineOrPortalUnreachableWithoutCaptivePortal() {
        val gsbWifi = com.gsbpulse.android.data.WifiInfoState(connected = true, ssid = "GSBWIFI", isGsbNetwork = true)
        val gsbVpnWifi = gsbWifi.copy(vpnActive = true)
        val onlineProbe = com.gsbpulse.android.data.InternetProbe(online = true, captivePortal = false)
        val offlineNoCaptive = com.gsbpulse.android.data.InternetProbe(online = false, captivePortal = false)
        val captiveProbe = com.gsbpulse.android.data.InternetProbe(online = false, captivePortal = true)
        val unreachablePortal = com.gsbpulse.android.data.PortalStatus(reachable = false, authenticated = false)
        val unauthPortal = com.gsbpulse.android.data.PortalStatus(reachable = true, authenticated = false)

        // Internet online (even if portal unreachable due to DNS/VPN) -> NEVER reconnect!
        assertFalse(
            com.gsbpulse.android.engine.PulseEngine.shouldAutoPilotAttemptLogin(
                autoPilot = true, wifi = gsbWifi, probe = onlineProbe, portal = unreachablePortal, yielded = false, freshWifiConnect = false
            )
        )
        // Portal unreachable & NOT captive portal (e.g., transient probe drop) -> NEVER loop blindly!
        assertFalse(
            com.gsbpulse.android.engine.PulseEngine.shouldAutoPilotAttemptLogin(
                autoPilot = true, wifi = gsbWifi, probe = offlineNoCaptive, portal = unreachablePortal, yielded = false, freshWifiConnect = false
            )
        )
        // Fresh join while VPN active & no captive portal -> do NOT reconnect blindly
        assertFalse(
            com.gsbpulse.android.engine.PulseEngine.shouldAutoPilotAttemptLogin(
                autoPilot = true, wifi = gsbVpnWifi, probe = offlineNoCaptive, portal = unreachablePortal, yielded = false, freshWifiConnect = true
            )
        )
        // Real captive portal while offline -> MUST reconnect!
        assertTrue(
            com.gsbpulse.android.engine.PulseEngine.shouldAutoPilotAttemptLogin(
                autoPilot = true, wifi = gsbWifi, probe = captiveProbe, portal = unreachablePortal, yielded = false, freshWifiConnect = false
            )
        )
        // Portal reachable and explicitly says unauthenticated while offline -> MUST reconnect!
        assertTrue(
            com.gsbpulse.android.engine.PulseEngine.shouldAutoPilotAttemptLogin(
                autoPilot = true, wifi = gsbWifi, probe = offlineNoCaptive, portal = unauthPortal, yielded = false, freshWifiConnect = false
            )
        )
        // Fresh GSB Wi-Fi join while offline without VPN -> allow initial login
        assertTrue(
            com.gsbpulse.android.engine.PulseEngine.shouldAutoPilotAttemptLogin(
                autoPilot = true, wifi = gsbWifi, probe = offlineNoCaptive, portal = unreachablePortal, yielded = false, freshWifiConnect = true
            )
        )
    }
}
