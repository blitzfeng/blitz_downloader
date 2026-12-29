package com.blitzfeng.blitzwatch

import androidx.test.platform.app.InstrumentationRegistry
import com.blitzfeng.blitzwatch.data.connection.CloudConnectionRepository
import com.blitzfeng.blitzwatch.data.connection.ConnectionFailure
import com.blitzfeng.blitzwatch.data.connection.KeystoreConnectionStore
import com.blitzfeng.blitzwatch.data.connection.Problem
import com.blitzfeng.blitzwatch.data.connection.SavedConnection
import com.blitzfeng.blitzwatch.data.connection.Session
import com.blitzfeng.blitzwatch.data.connection.parseSite
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.security.KeyStore
import java.util.UUID

internal class KeystoreConnectionTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "p11-storage-test"
    private val record = File(context.noBackupFilesDir, name)
    private val pending = File(context.noBackupFilesDir, "$name.new")
    private val alias = "com.blitzfeng.blitzwatch.$name.v1"
    private val store get() = KeystoreConnectionStore(context, name)

    @After fun removeTestRecord() {
        pending.delete()
        record.delete()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null); deleteEntry(alias) }
    }

    @Test fun clearHomeLoginDropsPendingFileAndKeyWithoutErasingOtherStore() {
        val home = KeystoreConnectionStore(context, "$name-home")
        val saved = SavedConnection(Session(parseSite("https://home.invalid/"), 12, UUID.randomUUID().toString()), "home")
        try {
            store.write(saved)
            home.write(saved)
            val previous = File(context.noBackupFilesDir, "$name-home")
            val partial = File(context.noBackupFilesDir, "$name-home.new")
            previous.copyTo(partial, overwrite = true)
            home.clear()
            home.clear()
            assertNull(home.read())
            assertFalse(partial.exists())
            assertFalse(KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                .containsAlias("com.blitzfeng.blitzwatch.$name-home.v1"))
            assertEquals(saved.scope, store.read()?.scope)
        } finally {
            home.clear()
        }
    }

    @Test fun authenticatedRestoreRandomIvNoPlaintextAndFailedWritePreservesOldRecord() {
        val token = UUID.randomUUID().toString()
        val session = Session(parseSite("https://local.invalid/offline/site/"), 987654, token)
        val original = SavedConnection(session, "testLibrary")
        store.write(original)
        val first = record.readBytes()
        store.write(original)
        val second = record.readBytes()
        assertFalse(first.contentEquals(second))
        for (text in listOf("local.invalid", "testLibrary", "987654", token)) {
            assertFalse(second.decodeToString().contains(text))
        }
        val key = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.getKey(alias, null)
        assertNull(key.encoded)
        assertTrue(pending.mkdir())
        assertTrue(runCatching { store.write(SavedConnection(session, "next")) }.isFailure)
        assertTrue(pending.delete())
        assertArrayEquals(second, record.readBytes())
        val restored = requireNotNull(store.read())
        assertEquals(original.scope, restored.scope)
        assertTrue(token == restored.session.token)
        second[second.lastIndex] = (second.last().toInt() xor 1).toByte()
        record.writeBytes(second)
        val failure = runCatching { runBlocking { CloudConnectionRepository(store).restore() } }.exceptionOrNull()
        assertEquals(Problem.UNLOCK, (failure as ConnectionFailure).problem)
        assertNull(failure.cause)
        store.write(original)
        assertEquals(original.scope, store.read()?.scope)
    }
}
