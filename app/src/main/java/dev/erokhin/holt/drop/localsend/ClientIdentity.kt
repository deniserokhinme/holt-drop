package dev.erokhin.holt.drop.localsend

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import dev.erokhin.holt.drop.quickshare.QsLogger
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import javax.net.ssl.SSLEngine
import javax.net.ssl.X509ExtendedKeyManager
import javax.security.auth.x500.X500Principal

/**
 * The TV's own certificate for sending to LocalSend apps over HTTPS: they require one from the
 * sender (mutual TLS) and take its SHA-256 as the sender's fingerprint. Any self-signed one does;
 * LocalSend checks neither a chain nor the subject. Made once, kept in the Android Keystore.
 */
object ClientIdentity {
    private const val ALIAS = "holt-drop-localsend-client"

    @Volatile private var cached: ClientCertificate? = null

    /** Null if the keystore can't make one (then HTTPS LocalSend apps refuse the TV). */
    @Synchronized
    fun get(log: QsLogger): ClientCertificate? {
        cached?.let { return it }
        return runCatching { load() }
            .onFailure { log.log("LocalSend: no client certificate: $it") }
            .getOrNull()
            ?.also { cached = it }
    }

    private fun load(): ClientCertificate {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!store.containsAlias(ALIAS)) {
            // EC P-256: quick to make on a TV, and every TLS version can sign with it.
            val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, "AndroidKeyStore")
            generator.initialize(
                KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                    .setCertificateSubject(X500Principal("CN=Holt Drop"))
                    .build(),
            )
            generator.generateKeyPair()
        }
        val key = store.getKey(ALIAS, null) as PrivateKey
        val cert = store.getCertificate(ALIAS) as X509Certificate
        // As LocalSend writes fingerprints: SHA-256 of the DER certificate, upper-case hex.
        val fingerprint = MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02X".format(it) }
        val keyManager = object : X509ExtendedKeyManager() {
            private fun alias(keyType: Array<out String>?) = ALIAS.takeIf { keyType == null || keyType.any { it.equals("EC", true) } }
            override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = alias(keyType)
            override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) = alias(keyType)
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = arrayOf(ALIAS)
            override fun getCertificateChain(alias: String?) = arrayOf(cert)
            override fun getPrivateKey(alias: String?) = key
            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?): Array<String>? = null
            override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?): String? = null
        }
        return ClientCertificate(keyManager, fingerprint)
    }
}
