package com.blitzfeng.blitzwatch.data.connection

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.system.Os
import com.blitz.core.cloud.safeId
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal interface ConnectionStore {
    fun read(): SavedConnection?
    fun write(value: SavedConnection)
}

private const val VERSION = 1
private const val IV_BYTES = 12
private const val KEYSTORE = "AndroidKeyStore"
private const val TRANSFORMATION = "AES/GCM/NoPadding"

internal class KeystoreConnectionStore(
    private val context: Context,
    private val name: String = "watch-connection",
) : ConnectionStore {
    private val file get() = File(context.noBackupFilesDir, name)
    private val alias get() = "com.blitzfeng.blitzwatch.$name.v$VERSION"

    fun clear() {
        val keys = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        if (keys.containsAlias(alias)) keys.deleteEntry(alias)
        for (record in listOf(file, File(context.noBackupFilesDir, "$name.new"))) {
            check(!record.exists() || record.delete())
        }
    }

    private fun key(create: Boolean): SecretKey {
        val keys = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        (keys.getKey(alias, null) as? SecretKey)?.let { return it }
        check(create)
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).run {
            init(spec)
            generateKey()
        }
    }

    override fun read(): SavedConnection? {
        val record = file
        if (!record.exists()) return null
        require(record.length() in 30..81920L)
        val bytes = record.readBytes()
        require(bytes.first().toInt() == VERSION)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, bytes, 1, IV_BYTES))
        cipher.updateAAD(byteArrayOf(VERSION.toByte()))
        val offset = IV_BYTES + 1
        val plain = cipher.doFinal(bytes, offset, bytes.size - offset)
        return DataInputStream(ByteArrayInputStream(plain)).use {
            val site = parseSite(it.readUTF())
            val id = it.readLong()
            val library = it.readUTF()
            val token = it.readUTF()
            require(it.available() == 0 && id > 0 && safeId.matches(library) && validToken(token))
            SavedConnection(Session(site, id, token), library)
        }
    }

    override fun write(value: SavedConnection) {
        val plain = ByteArrayOutputStream()
        DataOutputStream(plain).use {
            it.writeUTF(value.scope.site)
            it.writeLong(value.scope.accountId)
            it.writeUTF(value.scope.libraryId)
            it.writeUTF(value.session.token)
        }
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key(true))
        check(cipher.iv.size == IV_BYTES)
        cipher.updateAAD(byteArrayOf(VERSION.toByte()))
        val encrypted = cipher.doFinal(plain.toByteArray())
        // 同目录换名是提交点。同步、关流或换名失败都不能移除旧文件。
        val destination = file
        val temporary = File(destination.parentFile, "$name.new")
        temporary.outputStream().use {
            it.write(VERSION)
            it.write(cipher.iv)
            it.write(encrypted)
            it.fd.sync()
        }
        Os.rename(temporary.path, destination.path)
    }
}
