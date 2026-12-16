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
}
