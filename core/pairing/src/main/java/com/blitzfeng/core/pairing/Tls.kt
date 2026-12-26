package com.blitzfeng.core.pairing

import okhttp3.tls.HeldCertificate
import java.net.Socket
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.*

internal val random = SecureRandom()
internal fun secret() = ByteArray(32).also(random::nextBytes).token()
internal fun X509Certificate.digest() = MessageDigest.getInstance("SHA-256").digest(encoded).token()

internal class ReceiverKey(ip: String) {
    private val key = HeldCertificate.Builder().ecdsa256().commonName("BlitzWatch")
        .addSubjectAlternativeName(ip).duration(180, TimeUnit.SECONDS).build()
    val pin = key.certificate.digest()
    val context = SSLContext.getInstance("TLS").apply {
        val password = secret().toCharArray()
        val keys = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry("pairing", key.keyPair.private, password, arrayOf(key.certificate))
        }
        val factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        factory.init(keys, password)
        init(factory.keyManagers, null, random)
    }
}

internal fun senderContext(qr: Invitation): SSLContext {
    val trust = object : X509TrustManager {
        override fun getAcceptedIssuers() = emptyArray<X509Certificate>()
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {
            throw CertificateException()
        }
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            val cert = chain.singleOrNull() ?: throw CertificateException()
            cert.checkValidity()
            if (cert.digest() != qr.pin || cert.subjectAlternativeNames?.any {
                    it[0] == 7 && it[1] == qr.ip
                } != true) throw CertificateException()
            cert.verify(cert.publicKey)
        }
    }
    return SSLContext.getInstance("TLS").apply { init(null, arrayOf(trust), random) }
}

internal fun SSLContext.secure(raw: Socket, ip: String, client: Boolean): SSLSocket {
    val ssl = socketFactory.createSocket(raw, ip, raw.port, true) as SSLSocket
    ssl.useClientMode = client
    ssl.enabledProtocols = ssl.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
    if (client) ssl.sslParameters = ssl.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
    ssl.soTimeout = 5000
    ssl.startHandshake()
    return ssl
}
