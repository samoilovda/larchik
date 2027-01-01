package icu.samoilov.archiver.bridge

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import icu.samoilov.archiver.bridge.net.Identity
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.time.Instant
import java.util.Date
import javax.security.auth.x500.X500Principal

/** The key lives in Android's key store and cannot be read out, not even by this app. It stays the same until the app is removed, so others can recognise this phone. */
internal object Keys {
    private const val NAME = "bridge"
    private const val STORE = "AndroidKeyStore"

    fun identity(): Identity {
        val store = KeyStore.getInstance(STORE).apply { load(null) }
        if (!store.containsAlias(NAME)) make()
        return Identity(store.getKey(NAME, null) as PrivateKey, store.getCertificate(NAME) as X509Certificate)
    }

    private fun make() {
        val spec = KeyGenParameterSpec.Builder(NAME, KeyProperties.PURPOSE_SIGN).setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
            // TLS hashes by itself and asks for a bare signature, hence NONE.
            .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
            .setCertificateSubject(X500Principal("CN=Bridge")).setCertificateSerialNumber(BigInteger(63, java.security.SecureRandom()).add(BigInteger.ONE))
            // Wide, since the clocks of two devices may disagree.
            .setCertificateNotBefore(Date.from(Instant.parse("2020-01-01T00:00:00Z"))).setCertificateNotAfter(Date.from(Instant.parse("2049-12-31T00:00:00Z"))).build()
        KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, STORE).apply { initialize(spec) }.generateKeyPair()
    }
}
