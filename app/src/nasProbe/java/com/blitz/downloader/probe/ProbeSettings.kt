package com.blitz.downloader.probe

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.blitz.downloader.config.AiConnectionConfig
import com.blitz.downloader.config.AiService
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class ProbeSettings(
    val profile: Profile? = null, val site: String = "", val login: String = "",
    val password: String = "", val folder: String = "Collections",
    val service: AiService = AiService.OPENAI, val key: String = "",
    val model: String = AiConnectionConfig.DEFAULT_OPENAI_MODEL,
    val compact: Boolean = true, val selectCell: Boolean = false, val video: Boolean = false,
    val dualStack: Boolean = true, val speed: SpeedPlan = SpeedPlan()
) {
    fun encode(): ByteArray = JSONObject()
        .put("profile",profile?.savedFields()).put("site",site).put("login",login)
        .put("password",password).put("folder",folder).put("service",service.id)
        .put("key",key).put("model",model).put("compact",compact)
        .put("selectCell",selectCell).put("video",video).put("dualStack",dualStack)
        .put("seconds",speed.seconds).put("mib",speed.mib).put("lanes",speed.lanes)
        .put("kib",speed.kib).put("compare",speed.compare).toString().toByteArray()

    companion object {
        fun decode(bytes: ByteArray): ProbeSettings = with(JSONObject(bytes.decodeToString())) {
            val service = AiService.entries.single { it.id == getString("service") }
            ProbeSettings(
                if (has("profile")) Profile.parse(getString("profile")) else null,
                getString("site"),getString("login"),getString("password"),getString("folder"),
                service,getString("key"),getString("model"),getBoolean("compact"),
                getBoolean("selectCell"),service == AiService.OPENAI && getBoolean("video"),
                optBoolean("dualStack",true),
                SpeedPlan(optInt("seconds",60),optInt("mib",256),optInt("lanes",2),
                    optInt("kib",1024),optBoolean("compare",true))
            )
        }
    }
}

internal class ProbeVault(context: Context, name: String = "probe.settings.v1") {
    private val alias = name
    private val file = AtomicFile(File(context.noBackupFilesDir,name))
    private fun store() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    private fun key() = store().getKey(alias,null) as? SecretKey
    private fun generate() = KeyGenerator.getInstance("AES","AndroidKeyStore").run {
        init(KeyGenParameterSpec.Builder(alias,KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes("GCM").setEncryptionPaddings("NoPadding").build())
        generateKey()
    }

    // 跨页面重建串行访问，防止清除与旧页面写入交错。
    private companion object { val lock = Any() }

    fun save(value: ProbeSettings) = synchronized(lock) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE,key() ?: generate())
        check(cipher.iv.size == 12)
        val payload = cipher.iv + cipher.doFinal(value.encode())
        val out = file.startWrite()
        try {
            out.write(payload)
            file.finishWrite(out)
        } catch (e: Throwable) {
            file.failWrite(out)
            throw e
        }
    }

    fun load(): ProbeSettings? = synchronized(lock) {
        val bytes = try { file.readFully() } catch (_: java.io.FileNotFoundException) { return null }
        require(bytes.size >= 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE,requireNotNull(key()),GCMParameterSpec(128,bytes,0,12))
        ProbeSettings.decode(cipher.doFinal(bytes,12,bytes.size - 12))
    }

    fun clear() = synchronized(lock) {
        file.delete()
        store().deleteEntry(alias)
        check(!file.baseFile.exists())
    }
}
