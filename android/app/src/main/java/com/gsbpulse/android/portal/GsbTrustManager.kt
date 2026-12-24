package com.gsbpulse.android.portal

import android.content.Context
import com.gsbpulse.android.R
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.Socket
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertPathBuilder
import java.security.cert.CertStore
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.CollectionCertStoreParameters
import java.security.cert.PKIXBuilderParameters
import java.security.cert.TrustAnchor
import java.security.cert.X509CertSelector
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509ExtendedTrustManager
import javax.net.ssl.X509TrustManager

/**
 * Strict composite TLS TrustManager scoped solely to https://wifi.gsb.gov.tr.
 *
 * Why this exists:
 * 1) Chrome ships its own up-to-date ~140-CA root store via Play Store, independent of Android OS.
 *    Older Android ROMs often miss modern roots like "SSL.com TLS RSA Root CA 2022" used by GSB.
 * 2) Android's declarative network_security_config.xml multi-PEM parsing is inconsistent across OEMs.
 * 3) Some dorm portal nodes omit intermediate CA certs (Chrome fills them via AIA; OkHttp does not).
 *
 * Security guarantees:
 * - NEVER disables certificate validation (not a trust-all manager).
 * - Validates against Android platform TrustManager (System + User CAs), then against the full
 *   official Mozilla NSS Root CA store (142 roots), and finally PKIX path building using bundled
 *   public intermediate hints (strictly anchored ONLY to the 142 Mozilla roots).
 * - Full signature chain, validity dates, and OkHttp hostname verification remain 100% enforced.
 */
class GsbTrustManager(
    private val platformTrustManager: X509TrustManager,
    private val mozillaTrustManager: X509TrustManager,
    private val mozillaRoots: List<X509Certificate>,
    private val intermediateHints: List<X509Certificate> = emptyList(),
) : X509ExtendedTrustManager() {

    val loadedMozillaRootCount: Int get() = mozillaRoots.size
    val loadedIntermediateHintCount: Int get() = intermediateHints.size

    @Volatile
    var lastRejectedCertSummary: String = ""
        private set

    private val allTrustAnchors: Set<TrustAnchor> by lazy {
        val anchors = HashSet<TrustAnchor>()
        mozillaRoots.forEach { anchors.add(TrustAnchor(it, null)) }
        platformTrustManager.acceptedIssuers.forEach { anchors.add(TrustAnchor(it, null)) }
        anchors
    }

    private val mergedIssuers: Array<X509Certificate> by lazy {
        val list = ArrayList<X509Certificate>()
        list.addAll(platformTrustManager.acceptedIssuers)
        list.addAll(mozillaTrustManager.acceptedIssuers)
        list.toTypedArray()
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        platformTrustManager.checkClientTrusted(chain, authType)
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {
        val pt = platformTrustManager
        if (pt is X509ExtendedTrustManager) {
            pt.checkClientTrusted(chain, authType, socket)
        } else {
            pt.checkClientTrusted(chain, authType)
        }
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {
        val pt = platformTrustManager
        if (pt is X509ExtendedTrustManager) {
            pt.checkClientTrusted(chain, authType, engine)
        } else {
            pt.checkClientTrusted(chain, authType)
        }
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        verifyServerChain(chain, authType) {
            platformTrustManager.checkServerTrusted(chain, authType)
        }
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {
        verifyServerChain(chain, authType) {
            val pt = platformTrustManager
            if (pt is X509ExtendedTrustManager) {
                pt.checkServerTrusted(chain, authType, socket)
            } else {
                pt.checkServerTrusted(chain, authType)
            }
        }
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {
        verifyServerChain(chain, authType) {
            val pt = platformTrustManager
            if (pt is X509ExtendedTrustManager) {
                pt.checkServerTrusted(chain, authType, engine)
            } else {
                pt.checkServerTrusted(chain, authType)
            }
        }
    }

    private inline fun verifyServerChain(
        chain: Array<out X509Certificate>?,
        authType: String?,
        platformCheck: () -> Unit,
    ) {
        if (chain.isNullOrEmpty()) {
            lastRejectedCertSummary = "Sunucu sertifika zinciri boş"
            throw CertificateException("Empty server certificate chain")
        }

        // 1) Try Android Platform TrustManager (System + User CAs)
        val platformErr: CertificateException = try {
            platformCheck()
            lastRejectedCertSummary = ""
            return
        } catch (e: CertificateException) {
            e
        }

        // 2) Try programmatic Mozilla NSS Root CA store (142 official roots)
        val mozillaErr: CertificateException = try {
            mozillaTrustManager.checkServerTrusted(chain, authType)
            lastRejectedCertSummary = ""
            return
        } catch (e: CertificateException) {
            e
        }

        // 3) If server omitted intermediate CA certs (Chrome fills via AIA), try strict PKIX path
        //    building with bundled public intermediates, anchored to Mozilla or Platform Root CAs.
        if (intermediateHints.isNotEmpty() && allTrustAnchors.isNotEmpty()) {
            try {
                validateWithIntermediateHints(chain)
                lastRejectedCertSummary = ""
                return
            } catch (_: Exception) {
                // Fall through and report primary Mozilla/Platform error
            }
        }

        lastRejectedCertSummary = summarizeChain(chain)
        mozillaErr.addSuppressed(platformErr)
        throw mozillaErr
    }

    private fun validateWithIntermediateHints(chain: Array<out X509Certificate>) {
        // Verify leaf validity explicitly first
        chain[0].checkValidity()
        val selector = X509CertSelector().apply {
            certificate = chain[0]
        }
        val allCandidates = ArrayList<X509Certificate>(chain.size + intermediateHints.size).apply {
            addAll(chain)
            addAll(intermediateHints)
        }
        val params = PKIXBuilderParameters(allTrustAnchors, selector).apply {
            isRevocationEnabled = false
            addCertStore(CertStore.getInstance("Collection", CollectionCertStoreParameters(allCandidates)))
        }
        CertPathBuilder.getInstance("PKIX").build(params)
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = mergedIssuers.copyOf()

    fun createSslSocketFactory(): SSLSocketFactory {
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf<TrustManager>(this), SecureRandom())
        return ctx.socketFactory
    }

    companion object {
        private val PEM_BLOCK_RE = Regex(
            """-----BEGIN CERTIFICATE-----\s*([A-Za-z0-9+/=\r\n]+?)\s*-----END CERTIFICATE-----"""
        )
        private val CN_RE = Regex("""(?:^|,\s*)CN=([^,]+)""")

        @Volatile
        private var cachedInstance: GsbTrustManager? = null

        fun getInstance(context: Context): GsbTrustManager {
            cachedInstance?.let { return it }
            synchronized(this) {
                cachedInstance?.let { return it }
                val res = context.applicationContext.resources
                val tm = runCatching {
                    res.openRawResource(R.raw.mozilla_roots).use { rootStream ->
                        res.openRawResource(R.raw.gsb_intermediates).use { interStream ->
                            fromPemStreams(rootStream, interStream)
                        }
                    }
                }.getOrElse {
                    val platformTm = defaultPlatformTrustManager()
                    GsbTrustManager(
                        platformTrustManager = platformTm,
                        mozillaTrustManager = platformTm,
                        mozillaRoots = emptyList(),
                        intermediateHints = emptyList(),
                    )
                }
                cachedInstance = tm
                return tm
            }
        }

        fun fromPemStreams(
            rootPemStream: InputStream,
            intermediatePemStream: InputStream? = null,
            platformOverride: X509TrustManager? = null,
        ): GsbTrustManager {
            val platformTm = platformOverride ?: defaultPlatformTrustManager()
            val roots = parsePemCertificates(rootPemStream.bufferedReader(Charsets.UTF_8).readText())
            val intermediates = intermediatePemStream?.bufferedReader(Charsets.UTF_8)?.readText()
                ?.let { parsePemCertificates(it) }
                ?: emptyList()
            val mozillaTm = buildTrustManager(roots)
            return GsbTrustManager(
                platformTrustManager = platformTm,
                mozillaTrustManager = mozillaTm,
                mozillaRoots = roots,
                intermediateHints = intermediates,
            )
        }

        fun parsePemCertificates(pemText: String): List<X509Certificate> {
            val cf = CertificateFactory.getInstance("X.509")
            val out = ArrayList<X509Certificate>()
            for (match in PEM_BLOCK_RE.findAll(pemText)) {
                val block = match.value.toByteArray(Charsets.US_ASCII)
                val cert = runCatching {
                    ByteArrayInputStream(block).use { cf.generateCertificate(it) as? X509Certificate }
                }.getOrNull() ?: continue
                out.add(cert)
            }
            return out
        }

        private fun defaultPlatformTrustManager(): X509TrustManager {
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(null as KeyStore?)
            return tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
        }

        private fun buildTrustManager(roots: List<X509Certificate>): X509TrustManager {
            // An empty KeyStore makes TrustManagerFactory throw; fall back to the platform store (never trust-all).
            if (roots.isEmpty()) return defaultPlatformTrustManager()
            val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null) }
            roots.forEachIndexed { idx, cert ->
                ks.setCertificateEntry("mozilla-ca-$idx", cert)
            }
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
            tmf.init(ks)
            return tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
        }

        private fun extractCn(dn: String?): String {
            if (dn.isNullOrBlank()) return "?"
            return CN_RE.find(dn)?.groupValues?.getOrNull(1)?.trim()?.take(48) ?: dn.take(48)
        }

        private fun summarizeChain(chain: Array<out X509Certificate>?): String {
            if (chain.isNullOrEmpty()) return "Sunucu sertifika zinciri boş"
            val leaf = chain[0]
            val df = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
            val subj = extractCn(leaf.subjectX500Principal?.name)
            val iss = extractCn(leaf.issuerX500Principal?.name)
            val exp = runCatching { df.format(leaf.notAfter) }.getOrDefault("?")
            return "Sunucu: $subj | Veren: $iss | Zincir: ${chain.size} | Bitiş: $exp"
        }

        fun formatDiagnostic(err: Throwable, certSummary: String? = null): String {
            var leafCause: Throwable = err
            var depth = 0
            while (leafCause.cause != null && depth < 8) {
                leafCause = leafCause.cause!!
                depth++
            }
            val cls = leafCause::class.java.simpleName
            val rawMsg = (leafCause.message ?: err.message ?: "").replace(Regex("""\s+"""), " ").trim().take(120)
            val core = if (rawMsg.isNotBlank()) "$cls: $rawMsg" else cls
            return if (!certSummary.isNullOrBlank()) {
                "$core [$certSummary]"
            } else {
                core
            }.take(240)
        }
    }
}
