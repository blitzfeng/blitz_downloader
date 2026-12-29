package com.blitz.core.nas

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.security.KeyStore

class NasVaultTest {
    @Test fun roundTripTamperAndClear() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        check(app.packageName == "com.blitz.core.nas.test")
        val alias = "nas-vault-test"
        val file = File(app.noBackupFilesDir, alias)
        val store = NasVault(app, alias)
        try {
            val profile = EasyTierProfile.parse("""
                network_name = "local-vault-test"
                network_secret = "test-only-not-a-real-secret"
                ipv4 = "10.4.5.3/24"
                uri = "udp://192.0.2.1:11010"
            """.trimIndent())
            val config = HomeConfig(siteAddress("https://nas.example.org:5245/"), profile, true, true, 13)
            store.save(config)
            val bytes = file.readBytes()
            assertFalse(bytes.decodeToString().contains("test-only"))
            assertFalse(bytes.decodeToString().contains("nas.example.org"))
            assertArrayEquals(config.encode(), NasVault(app, alias).load()!!.encode())
            bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
            file.writeBytes(bytes)
            assertTrue(runCatching { store.load() }.isFailure)
        } finally {
            store.clear()
        }
        assertNull(store.load())
        assertFalse(file.exists())
        assertFalse(KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.containsAlias(alias))
    }
}
