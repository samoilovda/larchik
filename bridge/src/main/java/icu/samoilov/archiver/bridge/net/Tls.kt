package icu.samoilov.archiver.bridge.net

import java.net.Socket
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSession
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

internal fun fingerprint(certificate: X509Certificate): String = MessageDigest.getInstance("SHA-256").digest(certificate.encoded).joinToString("") { "%02x".format(it) }

/** The certificate the other side proved to own, or null if it showed none. */
internal fun SSLSession.shown(): String? = try { (peerCertificates.firstOrNull() as? X509Certificate)?.let(::fingerprint) } catch (_: Exception) { null }

/** The key of this device. The certificate is signed by itself: what counts is its fingerprint. */
internal class Identity(private val key: PrivateKey, private val certificate: X509Certificate) {
    val fingerprint = fingerprint(certificate)

    private val own = object : X509ExtendedKeyManager() {
        override fun getClientAliases(type: String?, issuers: Array<out Principal>?) = arrayOf("me")
        override fun chooseClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = "me"
        override fun chooseEngineClientAlias(types: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) = "me"
        override fun getServerAliases(type: String?, issuers: Array<out Principal>?) = if (fits(type)) arrayOf("me") else null
        override fun chooseServerAlias(type: String?, issuers: Array<out Principal>?, socket: Socket?) = if (fits(type)) "me" else null
        override fun chooseEngineServerAlias(type: String?, issuers: Array<out Principal>?, engine: SSLEngine?) = if (fits(type)) "me" else null
        override fun getCertificateChain(alias: String?) = arrayOf(certificate)
        override fun getPrivateKey(alias: String?) = key
        private fun fits(type: String?) = type == null || type.startsWith("EC") == (certificate.publicKey.algorithm == "EC")
    }

    fun context(pin: Pin): SSLContext = SSLContext.getInstance("TLS").apply { init(arrayOf(own), arrayOf(pin), null) }
}

/**
 * Instead of an authority, which local devices do not have, a certificate is held against the fingerprint the device announced.
 * With nothing [expected] any certificate passes and its fingerprint is what the user gets to see: that is how a first meeting works,
 * and someone on the same Wi-Fi can be the one who is met. TLS itself still checks that the other side has the key.
 */
@Suppress("CustomX509TrustManager")
internal class Pin(private val expected: String?) : X509ExtendedTrustManager() {
    @Volatile var wrong = false
        private set

    private fun check(chain: Array<out X509Certificate>?) {
        val shown = chain?.firstOrNull()?.let(::fingerprint) ?: throw CertificateException("no certificate")
        if (expected != null && shown != expected) { wrong = true; throw CertificateException("another device") }
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, type: String?) = check(chain)
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, type: String?, socket: Socket?) = check(chain)
    override fun checkServerTrusted(chain: Array<out X509Certificate>?, type: String?, engine: SSLEngine?) = check(chain)
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, type: String?) = check(chain)
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, type: String?, socket: Socket?) = check(chain)
    override fun checkClientTrusted(chain: Array<out X509Certificate>?, type: String?, engine: SSLEngine?) = check(chain)
    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}
