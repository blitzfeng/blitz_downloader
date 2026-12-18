package com.blitz.downloader.data

import com.blitz.downloader.BlitzApp
import com.blitz.downloader.data.db.*
import com.blitz.downloader.model.PreferenceJudgment
import com.blitz.downloader.model.PreferenceManifest
import com.blitz.downloader.model.PreferenceSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import org.robolectric.shadows.ShadowEnvironment
import org.robolectric.util.ReflectionHelpers
import java.io.File

/** 仅绑定学习资料读取需要的上下文，测试进程不启动自动备份和学习任务。 */
class DiagnosticLearningApp : BlitzApp() {
    override fun onCreate() {
        ReflectionHelpers.setStaticField(BlitzApp::class.java,"instance",this)
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = DiagnosticLearningApp::class, manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DiagnosticLearningTest {
    @Test fun previewTracksWholeVideoExclusionsAndRestorationWithoutSending() = runBlocking(Dispatchers.IO) {
        val app = BlitzApp.instance
        val room = androidx.room.Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        try {
            val snapshot = Snapshot(newUuid(), "current", "openai", "fixture", listOf(InputPart("合成输入")),
                mapOf("1" to "蓝"),emptyMap(),emptyMap(),null,listOf("historical", "other", "threshold"),
                emptyMap(),emptyMap(),emptyList(),emptyMap(),null,emptyList(),"{}",listOf("1"),
                historySources = listOf("historical", "other"))
            val session = DiagnosticSession(app,room)
            val references = room.aiReferenceDao()
            references.setExcluded(listOf("unrelated","historical","threshold","other"),true,1)
            val expected = listOf(ExcludedWork("historical",false), ExcludedWork("other",false))
            assertEquals(expected,session.excludedWorks(snapshot))
            references.setExcluded(listOf("current"),true,2)
            assertEquals(expected,session.excludedWorks(snapshot))
            assertTrue(session.excludedWorks(snapshot.copy(historySources = emptyList(), sources = listOf("threshold"))).isEmpty())
            assertTrue(session.excludedWorks(snapshot.copy(historySources = null, sources = emptyList(), thresholds = emptyList())).isEmpty())
            assertTrue(room.aiPreferenceDao().isExcluded("current"))
            references.setExcluded(listOf("historical"),false,3)
            assertEquals(expected.takeLast(1),session.excludedWorks(snapshot))
            references.setExcluded(listOf("other"),false,4)
            assertTrue(session.excludedWorks(snapshot).isEmpty())
            assertEquals(listOf("current","threshold","unrelated"),references.excludedVideoIds())
        } finally { room.close() }
    }

    @Test fun missingOrRevokedEvidenceInvalidatesSource() = runBlocking(Dispatchers.IO) {
        val app = BlitzApp.instance
        val sandbox = File(app.cacheDir,"synthetic-public").canonicalFile
        ShadowEnvironment.setExternalStoragePublicDirectory(sandbox.toPath())
        val root = DiagnosticStorage.root(app).canonicalFile
        check(root == File(sandbox,"Download/bDouyin/ai-diagnostics/analyses"))
        val room = AppDatabase.open(app,"learning-${newUuid()}.db")
        try {
            val id = newUuid()
            val video = "learning-$id"
            val tags = listOf(TagEntity("蓝",id=1))
            room.tagDao().insert(tags.single())
            room.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId=video,downloadType="post",userName="sample"))
            room.videoTagDao().insert(VideoTagEntity(video,"蓝"))
            val analyses = room.videoAiAnalysisDao()
            val analysis = analyses.insert(VideoAiAnalysisEntity(awemeId=video,provider="openai",model="mock",
                profileVersion=1,succeeded=true,createdAtMillis=1,analysisUuid=id))
            val bytes = File("../tools/diagnostics/sample").walk().first { it.extension=="jpg" }.readBytes()
            val image = DiagnosticStorage.picture("图0",bytes,"high",null)
            val snapshot = Snapshot(id,video,"openai","mock",listOf(InputPart("样例"),InputPart(image=image)),
                mapOf("1" to "蓝"),emptyMap(),emptyMap(),null,emptyList(),emptyMap(),emptyMap(),
                emptyList(),emptyMap(),null,emptyList(),"{}",emptyList())
            val archive = DiagnosticStorage.archive(app)
            archive.publish(snapshot,pictures=mapOf(image.path to bytes))
            val event = DiagnosticEvent(id,"corrections",order=1,state="确认",targets=listOf("1"),
                question="人工依据",pictures=listOf(image),learn=true)
            archive.publish(snapshot,event)
            val row = DiagnosticCorrection(id,1,event.id,video,event.question,archiveJson.toJson(event.pictures),true,false)
            repeat(2) { analyses.saveCorrection(row) }
            assertTrue(analyses.reviewedCorrections(video).isEmpty())
            room.videoTagFeedbackDao().insertAll(listOf(VideoTagFeedbackEntity(awemeId=video,analysisId=analysis,
                tagId=1,kind="MISSED",confidence=null,createdAtMillis=2)))
            val cases = AiPreferenceCases(room)
            assertNull(cases.read(video,tags)?.corrections)
            cases.update(video,mapOf("蓝" to (PreferenceJudgment.POSITIVE to PreferenceSource.HUMAN_ADD)),analysis)
            val current = requireNotNull(cases.get(video,tags))
            assertEquals("人工依据",current.corrections?.single()?.reason)
            val photo = PreferenceLearningPlanner.leaves(listOf(current),tags,emptyMap()).single().photos.single()
            assertEquals(photo.fingerprint,AiPreferenceCases.fileFingerprint(photo.path))
            val manifest = PreferenceManifest(listOf(current.stamp(false)),AiPreferenceCases.tagFingerprints(tags),1)
            val sources = PreferenceVersionSources(room,cases)
            assertNotNull(sources.check(null,manifest,tags))
            val file = File(root,"$id/${image.path}")
            assertTrue(file.delete())
            assertNull(cases.get(video,tags)?.corrections)
            assertNull(sources.check(null,manifest,tags))
            file.writeBytes(bytes)
            assertNotNull(sources.check(null,manifest,tags))
            room.aiReferenceDao().setExcluded(listOf(video),true,3)
            assertNull(cases.get(video,tags))
            room.aiReferenceDao().setExcluded(listOf(video),false,4)
            analyses.saveCorrection(row.copy(revoked=true))
            assertNull(cases.get(video,tags)?.corrections)
            assertNull(sources.check(null,manifest,tags))
            assertEquals(1,room.videoTagFeedbackDao().countByAwemeId(video))
        } finally { room.close() }
    }
}
