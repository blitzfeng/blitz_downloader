package com.blitz.downloader.data

import androidx.room.withTransaction
import androidx.test.platform.app.InstrumentationRegistry
import com.blitz.downloader.BlitzApp
import com.blitz.downloader.config.AppSettings
import com.blitz.downloader.data.db.*
import com.blitz.downloader.llm.*
import com.blitz.downloader.llm.providers.*
import com.blitz.downloader.model.*
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class CompositeIntegrationTest {
    @Test fun analyzeReviewAndFilter() = runBlocking<Unit> {
        val i=InstrumentationRegistry.getInstrumentation()
        val c=i.targetContext
        check(c.packageName.endsWith(".recoveryvalidation"))
        val db=BlitzApp.instance.database
        db.clearAllTables()
        val prefs=VideoSettings.prefs(c)
        val repo=VideoTagRepository(c,db)
        val videoFiles=mutableListOf<File>()
        val a=Attribution(Attribution.GROUP,listOf(Contributor(12,"lead",70),Contributor(3,"support",30)),Attribution.AI,Attribution.AI)
        try {
            AppSettings.setAiSuggestionEnabled(c,true)
            AppSettings.setOpenAiConfig(c,"fixture","gpt-6.1-terra")
            prefs.edit().putBoolean("multi",false).commit()
            listOf(TagEntity("性感",id=12),TagEntity("纯欲",id=3),TagEntity("夯",id=99)).forEach { db.tagDao().insert(it) }
            listOf("u","l","one","two","three").forEachIndexed { index,id ->
                val file=File.createTempFile("fixture",".mp4",c.cacheDir)
                videoFiles+=file
                i.context.assets.open(if(index==0) "video-tap.mp4" else "recovery-pattern.mp4").use { source ->
                    file.outputStream().use { source.copyTo(it) }
                }
                db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId=id,downloadType="post",userName="合成",filePath=file.path))
                ThresholdFrameChoice(c,CompositeScope.KEY,id,file).select(500)
            }
            val library=TagThresholdRepository(c,db,repo)
            library.saveExamples(TagThresholdExamples(CompositeScope.KEY,"u","","l",""),annotations=mapOf("u" to a))
            assertEquals(a,library.annotations()["u"])
            val scope=CompositeScope.forLead(12)
            listOf("u","l","one","two","three").forEachIndexed { i,id ->
                ThresholdFrameChoice(c,scope,id,videoFiles[i]).select(500)
            }
            val scoped=TagThresholdExamples(scope,"u","专属","l","")
            val legacyPair=db.tagThresholdDao().examples(CompositeScope.KEY)
            val legacyHash=db.referenceHash(legacyPair,emptyList())
            library.saveExamples(scoped,annotations=mapOf("u" to a.clearShares()))
            assertEquals(a.clearShares(),library.annotations(scope)["u"])
            assertEquals(a,library.annotations()["u"])
            assertEquals(legacyHash,db.referenceHash(legacyPair,emptyList()))
            library.removeMainExamples(scoped)
            assertEquals(legacyPair,db.tagThresholdDao().examples(CompositeScope.KEY))
            val loader=TagThresholdSuggestionLoader(c,db)
            val tags=db.tagDao().getAllEntities()
            assertTrue(loader.load("u",tags,null,true,composite=true).isEmpty())
            val frame=loader.load("one",tags,null,true,composite=true).single().upperFrame
            val fake=AiPreferenceLearningIntegrationTest.FakeProvider()
            var calls=0
            var activeScope:Long?=null
            val service=object:LlmProvider by fake {
                override val providerId="openai"
                override suspend fun generateTagSuggestion(request:TagSuggestionRequest):Result<TagSuggestionResponse> {
                    calls++
                    val mode=prefs.getInt("composite",0)
                    assertEquals(mode,request.compositeMode)
                    assertEquals(if(mode==0) 0 else if(activeScope!=null) 6 else 2,request.thresholds.sumOf { it.labelledFrames().size })
                    val prompt=TagSuggestionRequestBuilder.openAiText(request).toString()
                    if(mode>0) assertTrue(prompt.contains("综合审美"))
                    return Result.success(TagSuggestionResponse(VisualFeatureProfile(),
                        listOf(TagCandidate(12,.94f,listOf(0),"性感"),TagCandidate(3,.86f,listOf(0),"纯欲")),
                        composite=if(mode==0) null else CompositeResult(mode,0,a,"整体协调","反差程度","aesthetic",listOf(0),"pass",scope=activeScope)))
                }
            }
            val ai=AiTagSuggestionRepository(c) { service }
            suspend fun runMode(mode:Int):Long {
                prefs.edit().putInt("composite",mode).commit()
                val start=android.os.SystemClock.elapsedRealtime()
                val before=calls
                val outcome=ai.requestSuggestion("one","","合成",frame.jpegBytes,null).getOrThrow()
                assertEquals(before+1,calls)
                assertEquals(mode==2,"夯" in outcome.candidateTagNames)
                assertEquals(mode==2,outcome.needsThresholdReview)
                val check=db.thresholdVideoDao().get(outcome.analysisId)
                if(mode==2) assertTrue(check!=null && !check.reserved && !check.automatic) else assertNull(check)
                println("模式 $mode · 请求 1 · 参考图 ${if(mode==0) 0 else if(activeScope!=null) 6 else 2} · 本地 ${android.os.SystemClock.elapsedRealtime()-start} ms · 模拟无账单")
                return outcome.analysisId
            }
            runMode(0)
            runMode(1)
            val analysis=runMode(2)
            runMode(0)
            db.tagDao().insert(TagEntity("御姐",id=14))
            val other=a.copy(members=a.members.map { if(it.id==3L) it.copy(id=14) else it })
            library.saveExamples(scoped,supplements=ThresholdSupplements(
                listOf(ThresholdReference("three","排前"),ThresholdReference("two","优先")),emptyList()),
                annotations=mapOf("three" to other,"two" to a))
            val vocabulary=db.tagDao().getAllEntities()
            val groups=loader.load("one",vocabulary,null,true,composite=true,existing=setOf("性感","纯欲"))
            assertEquals(listOf(scope,CompositeScope.KEY),groups.map { it.ordinaryTagId })
            assertEquals("two",groups.first().supplements.first().frame.source)
            assertEquals(6,groups.sumOf { it.labelledFrames().size })
            activeScope=scope
            val scopedAnalysis=runMode(2)
            assertEquals(scope,db.thresholdVideoDao().get(scopedAnalysis)!!.tagId)
            prefs.edit().putInt("composite",0).commit()
            val disabled=vocabulary.map { if(it.id==12L) it.copy(enableAi=false) else it }
            assertEquals(CompositeScope.KEY,loader.load("one",disabled,null,true,composite=true).single().ordinaryTagId)
            assertTrue(loader.load("one",vocabulary,null,true,composite=false).isEmpty())
            val all=listOf("性感","纯欲","夯")
            repo.setTagsAsUserEdit("one",listOf("夯"))
            db.pendingAttribution("one",analysis,null)
            db.settleAttribution("one",analysis,false)
            assertNotNull(db.attributionDao().draft(analysis))
            repo.setTagsAsUserEdit("one",all)
            db.settleAttribution("one",analysis,true)
            assertEquals(a,db.attributionDao().current("one").attribution())
            assertTrue(db.corrections(emptySet()).isEmpty())
            val decision=AttributionEdit(a.copy(source="人工确认"),GROUP_YES)
            val revision=db.attributionDao().current("one")!!.revision
            val previous=db.downloadedVideoDao().getByAwemeId("one")!!.tagEditCount
            repeat(2) { repo.setTagsAsUserEdit("one",all,analysisId=analysis,attribution=decision) }
            assertEquals(previous,db.downloadedVideoDao().getByAwemeId("one")!!.tagEditCount)
            assertEquals(revision+1,db.attributionDao().current("one")!!.revision)
            db.reconcile("one",AttributionEdit(Attribution(),revision=revision))
            assertEquals(decision.value,db.attributionDao().current("one").attribution())
            assertTrue(runCatching {
                db.withTransaction {
                    repo.setTagsAsUserEdit("one",emptyList())
                    error("中断事务")
                }
            }.isFailure)
            assertEquals(all.toSet(),repo.getTagsForVideo("one").toSet())
            assertEquals(decision.value,db.attributionDao().current("one").attribution())
            assertEquals(1,db.corrections(emptySet()).size)
            assertTrue(db.corrections(setOf(12L)).isEmpty())
            assertEquals(setOf("one"),db.attributed(AttributionFilter(lead=12)))
            repo.setTagsAsUserEdit("two",all)
            val alternate=a.copy(members=a.members.reversed().map {
                it.copy(role=if(it.id==3L) "lead" else "support")
            })
            val dao=db.attributionDao()
            dao.save(AttributionDraft(987,"two",PreferenceJson.encode(alternate),0))
            db.settleAttribution("two",987,true)
            assertEquals(alternate,dao.current("two").attribution())
            assertEquals(setOf("two"),db.attributed(AttributionFilter(lead=3)))
            db.reconcile("two",analysis=987,undo=true)
            assertEquals("",dao.current("two").attribution().type)
            dao.save(AttributionDraft(988,"three",PreferenceJson.encode(a),0))
            db.settleAttribution("three",988,true)
            assertNull(dao.draft(988))
            assertNull(dao.current("three"))
            dao.save(AttributionDraft(989,"three",PreferenceJson.encode(a),0))
            dao.prune()
            assertNull(dao.draft(989))
            repo.setTagsAsUserEdit("three",all-"纯欲",attribution=AttributionEdit(Attribution.single(12)))
            db.applyUniform(listOf("one","two","three"),emptyList(),decision,repo)
            assertEquals(setOf("one","two"),db.attributed(AttributionFilter(type=Attribution.GROUP)))
            assertEquals(setOf("three"),db.attributed(AttributionFilter(type=Attribution.SINGLE)))
            repo.renameTag("性感","改名")
            assertEquals(12L,db.attributionDao().current("three").attribution().single)
            repo.deleteTag("纯欲")
            assertEquals(setOf("one","two"),db.attributed(AttributionFilter(type="")))
            db.applyUniform(listOf("three"),emptyList(),AttributionEdit(remove=true),repo)
            assertFalse("夯" in repo.getTagsForVideo("three"))
            prefs.edit().putInt("composite",0).commit()
        } finally {
            prefs.edit().remove("multi").remove("composite").commit()
            AppSettings.setOpenAiConfig(c,"","gpt-6.1-terra")
            AppSettings.setAiSuggestionEnabled(c,false)
            db.clearAllTables()
            videoFiles.forEach { it.delete() }
        }
    }
}
