package com.blitz.core.nas

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import okio.ByteString.Companion.decodeBase64
import okio.ByteString.Companion.encodeUtf8
import okio.ByteString.Companion.toByteString
import java.net.URI
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.MGF1ParameterSpec
import javax.crypto.Cipher
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource

internal fun personalSite(input: String): HttpUrl {
    val uri = try { URI(input.trim()) } catch (_: java.net.URISyntaxException) { throw IllegalArgumentException() }
    require(uri.host != null && uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null)
    val path = uri.rawPath.removeSuffix("/")
    require(path.isEmpty() || path.matches(Regex("(/[A-Za-z0-9_~-][A-Za-z0-9_.~-]*)+")))
    return (input.trim().removeSuffix("/") + "/").toHttpUrl().also { require(it.isHttps) }
}

internal fun seconds() = System.currentTimeMillis() / 1000
private val rng = SecureRandom()
internal fun nonce() = ByteArray(24).also { rng.nextBytes(it) }.toByteString().base64Url().trimEnd('=')

internal fun proofBytes(request: Request, stamp: String, id: String, auth: String, body: ByteArray): ByteArray {
    val path = request.url.encodedPath + (request.url.encodedQuery?.let { "?$it" } ?: "")
    return listOf(request.method, path, stamp, id, auth.encodeUtf8().sha256().hex(),
        body.toByteString().sha256().hex()).joinToString("\n").toByteArray()
}

// 同一应用安装在同一 VPS 使用稳定的安装标识，重试或退出后再次登录不占用新地址。
// 安装密钥本身不能登录或换取授权。卸载后无法恢复，切换站点不会共享公钥。
internal class InstallationKeys(site: HttpUrl, create: Boolean) {
    private val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private val alias = "nas.device." + site.toString().encodeUtf8().sha256().hex()
    private val signing = "$alias.sign"
    private val decrypt = "$alias.box"

    init {
        if (create && !store.containsAlias(signing)) {
            KeyPairGenerator.getInstance("EC", "AndroidKeyStore").apply {
                initialize(KeyGenParameterSpec.Builder(signing, KeyProperties.PURPOSE_SIGN)
                    .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                    .setDigests(KeyProperties.DIGEST_SHA256).build())
                generateKeyPair()
            }
        }
        if (create && !store.containsAlias(decrypt)) {
            KeyPairGenerator.getInstance("RSA", "AndroidKeyStore").apply {
                initialize(KeyGenParameterSpec.Builder(decrypt, KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(2048).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
                    .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA1).build())
                generateKeyPair()
            }
        }
    }

    val pub = checkNotNull(store.getCertificate(signing)).publicKey.encoded.toByteString().base64()
    val box = checkNotNull(store.getCertificate(decrypt)).publicKey.encoded.toByteString().base64()
    val fingerprint = pub.encodeUtf8().sha256().hex().take(16)

    fun unwrap(value: String): String {
        val cipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding")
        cipher.init(Cipher.DECRYPT_MODE, store.getKey(decrypt, null),
            OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT))
        return cipher.doFinal(requireNotNull(value.decodeBase64()).toByteArray()).decodeToString()
    }

    fun signed(request: Request, auth: String, body: ByteArray = byteArrayOf()): Request {
        val stamp = seconds().toString()
        val id = nonce()
        val signature = Signature.getInstance("SHA256withECDSA").run {
            initSign(store.getKey(signing, null) as PrivateKey)
            update(proofBytes(request, stamp, id, auth, body))
            sign().toByteString().base64()
        }
        return request.newBuilder().removeHeader("Authorization").apply {
            if (auth.isNotEmpty()) header("Authorization", auth)
        }.header("X-Time", stamp).header("X-Nonce", id).header("X-Proof", signature).build()
    }
}
