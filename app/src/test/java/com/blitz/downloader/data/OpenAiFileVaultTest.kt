package com.blitz.downloader.data

import com.blitz.downloader.config.*
import com.blitz.downloader.llm.ImagePart
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException

class OpenAiFileVaultTest {
    private val key = "fixture"
    private val img = byteArrayOf(4,5,6)
    private val media = OpenAiMedia.jpeg(img)
    private val grant = UploadGrant(account(key), FileUse.REFERENCE, setOf(media.hash), false)
    private val config = AiConnectionConfig(AiService.OPENAI,key)
    private val images = mapOf(1 to ImagePart(img,false), 2 to ImagePart(img,false))
    private var clock = System.currentTimeMillis() / 1000
    private var uploads = 0
    private var fail = false
    private var deletes = 0
    private val removed = mutableListOf<String>()
    private val uploaded = mutableListOf<Pair<FileUse,Int?>>()
    private var missing = false
    private val api = object : FileTransport {
        override fun upload(key: String, media: OpenAiMedia, seconds: Int?): RemoteFile {
            uploads++
            if (fail) throw IOException("HTTP 403")
            uploaded += media.use to seconds
            return RemoteFile("file-$uploads",seconds?.let { clock+it })
        }
        override fun lookup(key: String, id: String): RemoteFile? {
            if (fail) throw IOException()
            return if (missing) null else RemoteFile(id,null)
        }
        override fun delete(key: String, id: String) {
            if (fail) throw IOException()
            removed += id
            deletes++
        }
    }
    private val ledger = FileLedger()
    private fun create(state: FileLedger = ledger) = OpenAiFileVault(api,state,{},{clock})
    private val vault = create()
    private suspend fun sync() = vault.sync(key,grant,listOf(media,media)) { true }
    private suspend fun panel(clean: Boolean = false) = vault.inspect(key,setOf(media.hash),mapOf("词表" to "v1"), cleanup = clean)

    @Test fun removeSelectedMainVideoPreservesOtherFilesAndRetriesFailure() = runBlocking {
        ledger.owner = account(key)
        val main = ManagedFile(ledger.owner,"a",FileUse.THRESHOLD,RemoteFile("file-a",null))
        val other = main.copy(hash="b",remote=RemoteFile("file-b",null))
        val foreign = main.copy(owner=account("other"),remote=RemoteFile("file-foreign",null))
        val image = main.copy(use=FileUse.REFERENCE,hash=media.hash,remote=RemoteFile("file-img",clock+3600))
        val current = main.copy(use=FileUse.COMPARISON,temporary=true,remote=RemoteFile("file-current",clock+3600))
        ledger.files.addAll(listOf(main,other,foreign,image,current))
        val snapshot = AssetSnapshot(ledger.owner,emptyMap(),emptyMap())
        assertEquals(listOf(main,other),AssetPanel(snapshot,ledger,true).mainVideos)
        vault.removeMainVideo(key,main.copy(remote=RemoteFile("file-stale",null)))
        assertTrue(runCatching { vault.removeMainVideo(key,foreign) }.isFailure)
        vault.removeMainVideo(key,image)
        vault.removeMainVideo(key,current)
        assertEquals(0,deletes)

        fail = true
        vault.removeMainVideo(key,main)
        assertTrue(main.removing)
        assertEquals(listOf(other),AssetPanel(snapshot,ledger,true).mainVideos)
        fail = false
        panel(clean=true)
        assertEquals(listOf("file-a"),removed)
        assertEquals(listOf(other,foreign,image,current),ledger.files)
        vault.removeMainVideo(key,other)
        assertEquals(listOf("file-a","file-b"),removed)
        assertEquals(listOf(foreign,image,current),ledger.files)
    }

    @Test fun sharedMainSurvivesRestartButCurrentIsAlwaysReleased() = runBlocking {
        val f=File.createTempFile("main",".mp4")
        try {
            f.writeBytes(img)
            val main=OpenAiMedia.mp4(f,FileUse.THRESHOLD)
            val clip=Clip("u","动作",3,main.hash,999)
            val learn=ThresholdVideos.videoGrant(key,"upper",clip)
            val review=ThresholdVideos.videoGrant(key,"lower",clip.copy(id="second",reason="新理由"))
            vault.sync(key,learn,listOf(main)) { true }
            val ids=vault.videoFiles(learn,key)
            assertEquals("file-1",ids[main.hash])
            clock += 90*86400
            val gson=com.google.gson.Gson()
            val restored=create(gson.fromJson(gson.toJson(ledger),FileLedger::class.java))
            restored.sync(key,review,listOf(main)) { true }
            assertEquals(ids,restored.videoFiles(review,key))
            assertEquals(1,uploads)
            val tmp=OpenAiMedia.mp4(f,FileUse.COMPARISON)
            val current=ThresholdVideos.videoGrant(key,"current",clip)
            restored.sync(key,current,listOf(tmp)) { true }
            assertEquals("file-2",restored.videoFiles(current,key)[tmp.hash])
            assertEquals(listOf(FileUse.THRESHOLD to null, FileUse.COMPARISON to 3600),uploaded)
            restored.releaseTemporary(current,key)
            assertEquals(listOf("file-2"),removed)
            assertEquals(ids,restored.videoFiles(learn,key))
            assertTrue(runCatching { restored.sync(key,current,listOf(main)) { true } }.isFailure)
            assertTrue(runCatching { restored.sync("other",review,listOf(main)) { true } }.isFailure)
        } finally { f.delete() }
    }

    @Test fun lastReferenceCleanupIsDurableAndAccountScoped() = runBlocking {
        val f=File.createTempFile("sample",".mp4")
        try {
            f.writeBytes(img)
            val main=OpenAiMedia.mp4(f,FileUse.THRESHOLD)
            val grant=UploadGrant(account(key),FileUse.THRESHOLD,setOf(main.hash),false,"u")
            sync()
            vault.sync(key,grant,listOf(main)) { true }
            vault.reconcileVideos(key,mapOf("u" to main.hash,"v" to main.hash))
            vault.reconcileVideos(key,mapOf("u" to "changed","v" to main.hash))
            vault.reconcileVideos(key,mapOf("v" to null))
            vault.reconcileVideos("other",emptyMap())
            assertTrue(removed.isEmpty())
            fail=true
            assertTrue(vault.reconcileVideos(key,mapOf("v" to "replacement")))
            assertTrue(vault.videoFiles(grant,key).isEmpty())
            assertTrue(ledger.files.single { it.use==FileUse.THRESHOLD }.removing)
            fail=false
            assertFalse(create().reconcileVideos(key,emptyMap()))
            assertEquals(listOf("file-2"),removed)
            assertEquals(FileUse.REFERENCE,ledger.files.single().use)
        } finally { f.delete() }
    }

    @Test fun onlyConfirmedMissingCanReuploadAndLegacyIdsAreNotPermanent() = runBlocking {
        val f=File.createTempFile("video",".mp4")
        try {
            f.writeBytes(img)
            val main=OpenAiMedia.mp4(f,FileUse.THRESHOLD)
            val shared=UploadGrant(account(key),FileUse.THRESHOLD,setOf(main.hash),false)
            ledger.owner=account(key)
            ledger.files.add(ManagedFile(account(key),main.hash,FileUse.VIDEO,RemoteFile("file-old",clock+604800)))
            assertTrue(vault.videoFiles(shared,key).isEmpty())
            vault.sync(key,shared,listOf(main)) { true }
            fail=true
            assertTrue(runCatching { vault.sync(key,shared,listOf(main)) { true } }.isFailure)
            assertEquals(1,uploads)
            fail=false
            missing=true
            vault.sync(key,shared,listOf(main)) { true }
            assertEquals("file-2",vault.videoFiles(shared,key)[main.hash])
            assertEquals(2,uploads)
            vault.reconcileVideos(key,emptyMap())
            assertEquals(setOf("file-old","file-2"),removed.toSet())
        } finally { f.delete() }
    }

    @Test fun temporaryComparisonCannotUseAStoredLegacyGrant() = runBlocking {
        val file = File.createTempFile("sample", ".mp4")
        try {
            file.writeBytes(img)
            val learning = OpenAiMedia.mp4(file)
            val comparison = OpenAiMedia.mp4(file,FileUse.COMPARISON)
            val learn = UploadGrant(account(key),FileUse.VIDEO,setOf(learning.hash),false)
            val review = UploadGrant(account(key),FileUse.COMPARISON,setOf(comparison.hash),true)
            sync()
            assertTrue(vault.videoFiles(learn,key).isEmpty())
            assertTrue(runCatching { vault.sync(key,learn,listOf(comparison)) { true } }.isFailure)
            vault.sync(key,learn,listOf(learning)) { true }
            assertTrue(vault.videoFiles(review,key).isEmpty())
            vault.sync(key,review,listOf(comparison)) { true }
            assertNotEquals(vault.videoFiles(learn,key),vault.videoFiles(review,key))
            vault.releaseTemporary(review,key)
            assertFalse(vault.videoFiles(learn,key).isEmpty())
            vault.clearVideos(key)
            assertTrue(vault.videoFiles(learn,key).isEmpty())
            assertEquals(2,vault.acquire(config,images).ids.size)
            assertEquals(3,uploads)
        } finally { file.delete() }
    }

    @Test fun streamTypesAndExpiry() {
        val bodies = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            req.body?.let { b -> bodies += okio.Buffer().also { b.writeTo(it) }.readUtf8() }
            val json = when {
                req.url.toString().endsWith("file-main") -> """{"id":"file-main","expires_at":null}"""
                req.method == "POST" && "expires_after" !in bodies.last() -> """{"id":"file-main"}"""
                else -> """{"id":"file-123","expires_at":8000,"deleted":true}"""
            }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("ok")
                .body(json.toResponseBody()).build()
        }.build()
        val transport = OpenAiFiles(client)
        val temp = File.createTempFile("video",".mp4")
        try {
            temp.writeBytes(img)
            transport.upload(key,media,604800)
            transport.upload(key,OpenAiMedia.mp4(temp),3600)
            assertTrue("image/jpeg" in bodies[0] && "vision" in bodies[0] && "604800" in bodies[0])
            assertTrue("video/mp4" in bodies[1] && "user_data" in bodies[1] && "3600" in bodies[1])
            val main=OpenAiMedia.mp4(temp,FileUse.THRESHOLD)
            assertNull(transport.upload(key,main,null).expires)
            assertNull(transport.lookup(key,"file-main")!!.expires)
            assertNull(transport.upload(key,media,null).expires)
            assertTrue("vision" in bodies.last() && "expires_after" !in bodies.last())
            assertTrue("user_data" in bodies[2] && "expires_after" !in bodies[2])
            assertTrue(runCatching { transport.upload(key,OpenAiMedia.mp4(temp,FileUse.COMPARISON),null) }.isFailure)
            assertEquals(8000L,transport.lookup(key,"file-123")!!.expires)
            transport.delete(key,"file-123")
            assertTrue(temp.exists())
        } finally { temp.delete() }
    }

    @Test fun reuseAndDeferDeletionDuringRequest() = runBlocking {
        awaitAll(async { sync() }, async { sync() })
        assertEquals(1,uploads)
        val held = vault.acquire(config,images)
        assertEquals(listOf("file-1","file-1"),held.ids.values.toList())
        vault.inspect(key,emptySet(),emptyMap(),disable=true)
        assertTrue(vault.acquire(config,images).ids.isEmpty())
        assertEquals(0,deletes)
        held.release()
        assertEquals(1,deletes)
    }

    @Test fun staleUploadAndAccountChangesNeverReuse() = runBlocking {
        var checks = 0
        vault.sync(key,grant,listOf(media)) { ++checks < 3 }
        assertTrue(vault.acquire(config,images).ids.isEmpty())
        sync()
        assertTrue(create(FileLedger()).acquire(config,images).ids.isEmpty())
        assertTrue(runCatching { vault.sync("other",grant,listOf(media)) { true } }.isFailure)
        assertTrue(runCatching { vault.sync(key,UploadGrant(account(key),FileUse.VIDEO,setOf(media.hash),true),listOf(media)) { true } }.isFailure)
        vault.inspect("other",setOf(media.hash),emptyMap(),cleanup=true)
        assertEquals(1,deletes)
        assertTrue(vault.acquire(config,images).ids.isEmpty())
        assertTrue(panel(true).files.isEmpty())
    }

    @Test fun recoverExpiredFailedAndTemporary() = runBlocking {
        fail = true
        sync()
        assertEquals("HTTP 403",panel().errors[media.hash])
        fail = false
        sync()
        clock += 90 * 86400
        sync()
        assertEquals(listOf(FileUse.REFERENCE to null), uploaded)
        val lease = create().acquire(config,images)
        assertEquals(2,lease.ids.size)
        lease.release()
        val snapshot = AssetSnapshot(account(key), emptyMap(),mapOf("优秀" to media))
        assertTrue(AssetPanel(snapshot,panel(),true).needed.isEmpty())
        // 旧版已上传的图沿用原期限，过期后不能再引用。
        val old = ledger.files.single()
        ledger.files[0] = old.copy(remote=RemoteFile(old.remote.id,clock-1))
        assertTrue(vault.acquire(config,images).ids.isEmpty())
        panel(true)
        vault.sync(key,UploadGrant(account(key),FileUse.REFERENCE,setOf(media.hash),true),listOf(media)) { true }
        fail = true
        val restarted = create()
        assertTrue(restarted.inspect(key,setOf(media.hash),emptyMap(),cleanup=true).files.single().removing)
        fail = false
        assertTrue(panel(true).files.isEmpty())
    }

    @Test fun cancelledUploadIsNotPublishedAndCanBeCleaned() = runBlocking {
        var checks = 0
        val cancelled = runCatching {
            vault.sync(key,grant,listOf(media)) {
                if (++checks == 3) throw CancellationException()
                true
            }
        }
        assertTrue(cancelled.exceptionOrNull() is CancellationException)
        assertTrue(vault.acquire(config,images).ids.isEmpty())
        assertTrue(panel(true).files.isEmpty())
        assertEquals(1,deletes)
    }

    @Test fun changedTextDoesNotAuthorizePictures() = runBlocking {
        panel()
        val next = AssetSnapshot(account(key),mapOf("词表" to "v2"),mapOf("参考图" to media))
        val before = AssetPanel(next,panel(),true)
        assertEquals(listOf("词表"),before.changes)
        assertFalse(before.ledger.enabled)
        assertEquals(1,before.needed.size)
        sync()
        val after = AssetPanel(next,panel(),true)
        assertTrue(after.needed.isEmpty())
        assertEquals(listOf("词表"),after.changes)
    }
}
