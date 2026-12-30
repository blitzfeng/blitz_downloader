package com.blitz.core.nas

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal fun siteAddress(input: String, personal: Boolean = false): HttpUrl {
    val uri = URI(input.trim())
    require(uri.rawUserInfo == null && uri.rawPath in listOf("", "/") &&
        uri.rawQuery == null && uri.rawFragment == null && uri.host != null)
    val url = uri.toString().toHttpUrl()
    require(url.isHttps && (url.port == 5245 || personal && url.port == 5246) && '.' in url.host && !url.host.endsWith('.') &&
        url.host.any { it.isLetter() } && ':' !in url.host)
    return url
}

internal class HomeConfig(
    val site: HttpUrl,
    val profile: EasyTierProfile?,
    val allowP2p: Boolean,
    val selectMobile: Boolean,
    val customAddress: Int? = null,
) {
    init {
        require(customAddress == null || customAddress in 11..254)
        require(!allowP2p || profile != null)
        require(!selectMobile || allowP2p)
    }

    fun encode() = JSONObject().put("site", site.toString())
        .put("profile", profile?.savedFields()).put("allowP2p", allowP2p)
        .put("customAddress", customAddress).put("selectMobile", selectMobile).toString().toByteArray()

    companion object {
        fun decode(bytes: ByteArray) = with(JSONObject(bytes.decodeToString())) {
            HomeConfig(siteAddress(getString("site")),
                if (has("profile")) EasyTierProfile.parse(getString("profile")) else null,
                getBoolean("allowP2p"), getBoolean("selectMobile"),
                if (has("customAddress")) getInt("customAddress") else null)
        }
    }
}

internal interface ConfigStore {
    fun load(): HomeConfig?
    fun save(value: HomeConfig)
    fun clear()
}

internal class NasVault(context: Context, private val alias: String = "blitz.nas.transport.v1") : ConfigStore {
    private val file = AtomicFile(File(context.noBackupFilesDir, alias))
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun key() = store().getKey(alias, null) as? SecretKey
    private fun generate() = KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
        init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        generateKey()
    }

    @Synchronized override fun save(value: HomeConfig) = write(value.encode())

    @Synchronized fun write(value: ByteArray) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key() ?: generate())
        check(cipher.iv.size == 12)
        val payload = cipher.iv + cipher.doFinal(value)
        val out = file.startWrite()
        try {
            out.write(payload)
            file.finishWrite(out)
        } catch (e: Throwable) {
            file.failWrite(out)
            throw e
        }
    }

    @Synchronized override fun load(): HomeConfig? = read()?.let { HomeConfig.decode(it) }

    @Synchronized fun read(): ByteArray? {
        val bytes = try { file.readFully() } catch (_: java.io.FileNotFoundException) {
            check(!file.baseFile.exists())
            return null
        }
        require(bytes.size in 28..32768)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, requireNotNull(key()), GCMParameterSpec(128, bytes, 0, 12))
        return cipher.doFinal(bytes, 12, bytes.size - 12)
    }

    @Synchronized override fun clear() {
        file.delete()
        store().deleteEntry(alias)
        check(!file.baseFile.exists())
    }
}
