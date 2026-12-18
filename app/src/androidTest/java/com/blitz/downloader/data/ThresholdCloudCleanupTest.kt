package com.blitz.downloader.data

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.blitz.downloader.data.db.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.withLock
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class ThresholdCloudCleanupTest {
    @Test fun committedChangesOnlyReleaseTheLastReference() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val dao = db.tagThresholdDao()
        val files = listOf(1,2,1,3).map { n ->
            File.createTempFile("fixture",".mp4",context.cacheDir).apply { writeBytes(byteArrayOf(n.toByte())) }
        }
        val deleted = Channel<String>(Channel.UNLIMITED)
        val key = "fixture"
        val state = FileLedger(owner=account(key))
        val api = object : FileTransport {
            override fun upload(key: String,media: OpenAiMedia,seconds: Int?): RemoteFile =
                error("更换样例不应上传")
            override fun lookup(key: String,id: String): RemoteFile? = error("只应删除")
            override fun delete(key: String,id: String) { deleted.trySend(id).getOrThrow() }
        }
        val vault = OpenAiFileVault(api,state,{})
        var worker: Job? = null
        try {
            files.forEachIndexed { index, file ->
                db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId="v$index",downloadType="post",
                    userName="合成",filePath=file.path))
            }
            val pair = TagThresholdExamples(1,"v0","刚好","v1","略低")
            dao.saveExamples(pair)
            dao.saveExamples(pair.copy(tagId=2,upperVideoId="v2"))
            for (i in 0..1) {
                val hash = OpenAiMedia.mp4(files[i],FileUse.THRESHOLD).hash
                state.files.add(ManagedFile(account(key),hash,FileUse.THRESHOLD,RemoteFile("file-$i",null)))
            }
            worker = launch(Dispatchers.IO) { ThresholdVideoCleanup.watch(dao,{ key },{ vault }) }
            withTimeout(10000) {
                while (state.files.first().sourceIds?.size != 2) delay(50)
            }
            dao.saveExamples(pair.copy(upperVideoId="v3",lowerReason="仅改理由"))
            ThresholdVideoCleanup.serial.withLock {
                dao.saveLearningExamples(listOf(TagThresholdLearningExample(1,"v2","EXCELLENT",true,"亮点")))
                dao.deleteExamples(2)
                delay(250)
                assertTrue(deleted.tryReceive().isFailure)
            }
            assertTrue(dao.mainSources().any { it.awemeId=="v2" })
            ThresholdVideoCleanup.serial.withLock { ThresholdVideoCleanup.reconcile(dao,vault,key) }
            assertTrue(deleted.tryReceive().isFailure)
            dao.deleteExcellent(1)
            assertEquals("file-0",withTimeout(10000) { deleted.receive() })
            db.downloadedVideoDao().deleteByAwemeId("v1")
            assertEquals("file-1",withTimeout(10000) { deleted.receive() })
            assertTrue(files.all { it.exists() })
        } finally {
            worker?.cancelAndJoin()
            db.close()
            files.forEach { it.delete() }
        }
    }
}
