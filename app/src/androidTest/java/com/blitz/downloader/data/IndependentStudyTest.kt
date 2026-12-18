package com.blitz.downloader.data

import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.blitz.downloader.config.AppSettings
import com.blitz.downloader.data.db.*
import com.blitz.downloader.llm.*
import com.blitz.downloader.llm.providers.VideoFinding
import com.blitz.downloader.model.*
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class IndependentStudyTest {
    @Test fun separateSourcesFailureRetryAndRollback() = runBlocking {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val c = instrument.targetContext
        check(c.packageName.endsWith(".recoveryvalidation"))
        val db = Room.inMemoryDatabaseBuilder(c,AppDatabase::class.java).build()
        val files = listOf("video-tap.mp4","recovery-pattern.mp4").map { name ->
            File.createTempFile("independent",".mp4",c.cacheDir).also { file ->
                instrument.context.assets.open(name).use { input -> file.outputStream().use { input.copyTo(it) } }
            }
        }
        try {
            AppSettings.setAiSuggestionEnabled(c,true)
            AppSettings.setOpenAiConfig(c,"fixture","gpt-6.1-terra")
            val base = AiPreferenceLearningIntegrationTest.FakeProvider().apply { failAt = -1 }
            var history = 0
            var pictures = 0
            var videos = 0
            var merges = 0
            var fusions = 0
            var rollups = 0
            val seen = mutableSetOf<String>()
            val fake = object : LlmProvider by base {
                override val providerId = "openai"
                override suspend fun learnPreference(request: PreferenceLearningRequest): Result<PreferenceLearningResponse> {
                    if (request.thresholdRollup || request.partialVideo) {
                        assertTrue(request.images.isEmpty())
                        val refs = if (request.thresholdRollup) {
                            rollups++
                            if (rollups == 1) listOf("S1") else listOf("S1","S2")
                        } else {
                            val n = Regex("sourceNodeId").findAll(request.input).count()
                            assertTrue(n in 1..VIDEO_BATCH)
                            (1..n).map { "S$it" }
                        }
                        return Result.success(PreferenceLearningResponse(listOf(PreferenceRule("threshold",
                            listOf(901L,902L),"分批归纳",emptyList(),emptyList(),emptyList(),emptyList(),refs,
                            emptyList(),false)),LlmResponseDiagnostics("","{}")))
                    }
                    if (request.thresholdFusion) {
                        fusions++
                        assertTrue(request.images.isEmpty())
                        assertTrue(request.input.contains("图文依据1") && request.input.contains("综合判断2"))
                        assertFalse(request.input.contains("历史私有文本"))
                        assertFalse(request.input.contains("动态依据优秀案例"))
                        val refs = if (fusions == 1) listOf("P") else listOf("P","V")
                        return Result.success(PreferenceLearningResponse(
                            listOf(PreferenceRule("threshold",listOf(901L,902L),"融合正文",emptyList(),emptyList(),
                                emptyList(),emptyList(),refs,emptyList(),false)),LlmResponseDiagnostics("","{}")))
                    }
                    if (request.videoSynthesis) {
                        merges++
                        assertTrue(request.images.isEmpty())
                        assertTrue(request.input.contains("动作连贯"))
                        assertTrue(request.input.contains("动态依据优秀案例"))
                        assertFalse(request.input.contains("历史私有文本"))
                        assertFalse(request.input.contains("permission"))
                        val nodes = if (merges == 1) listOf("wrong") else listOf("S1","S2")
                        return Result.success(PreferenceLearningResponse(
                            listOf(PreferenceRule("threshold",listOf(901L,902L),"综合判断$merges",emptyList(),emptyList(),
                                emptyList(),emptyList(),nodes,emptyList(),false)),
                            LlmResponseDiagnostics("不应记录","""{"input_tokens":8}""")))
                    }
                    if (!request.thresholdImages) {
                        history++
                        assertTrue(request.historyOnly)
                        assertFalse(request.input.contains("thresholdDecisions"))
                        assertFalse(request.input.contains("动作连贯"))
                        val response = base.learnPreference(request).getOrThrow()
                        return Result.success(if (history == 1) response.copy(rules=listOf(
                            response.rules.single().copy(sourceNodeIds=listOf("wrong")))) else response)
                    }
                    pictures++
                    if (pictures > 2) {
                        assertTrue(request.input.contains("整体审美判断"))
                        assertTrue(request.input.contains("AI 自主分析"))
                        assertTrue(request.images.size <= 10)
                        seen.addAll(request.images.mapNotNull { it.second.source })
                    } else assertTrue(request.input.contains("动作连贯"))
                    assertFalse(request.input.contains("历史私有文本"))
                    assertTrue(request.images.size >= 2)
                    return Result.success(PreferenceLearningResponse(
                        listOf(PreferenceRule("threshold",listOf(901L,902L),"图文依据$pictures",emptyList(),emptyList(),
                            emptyList(),emptyList(),emptyList(),listOf("upper","lower"),false)),
                        LlmResponseDiagnostics("不应记录","""{"input_tokens":5}""")))
                }
            }
            val repo = AiPreferenceRepository(c,db) { listOf(fake) }
            val tags = VideoTagRepository(c,db)
            db.tagDao().insert(TagEntity("属性",id=901))
            db.tagDao().insert(TagEntity("夯",id=902))
            listOf("upper","lower","extra","ordinary").forEachIndexed { i,id ->
                db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId=id,downloadType="post",
                    userName="测试",desc="历史私有文本",filePath=files[i%2].path))
                tags.addTag(id,"属性")
                if (i < 3) ThresholdFrameChoice(c,901,id,files[i%2]).select(500)
            }
            repo.cases.update("ordinary",mapOf("属性" to (PreferenceJudgment.POSITIVE to PreferenceSource.HUMAN_ADD)))
            db.tagThresholdDao().saveExamples(TagThresholdExamples(901,"upper","动作连贯","lower","仅有片刻"))
            db.tagThresholdDao().saveLearningExamples(listOf(TagThresholdLearningExample(901,"extra","EXCELLENT",true,"稳定")))
            db.aiReferenceDao().setExcluded(listOf("upper","lower","extra"),true,1)
            val planner = StudyPlanner(repo)
            val preview = planner.preview(StudyKind.entries.toSet(),emptySet())
            assertEquals(preview.warnings.toString(),1,preview.pictures.size)
            assertEquals(1,preview.history?.cases)
            val option = preview.videos.single()
            val selected = option.selected(option.samples.map { it.selectionKey(901) }.toSet())
            val ids = planner.confirm(preview,setOf(901L),selected)
            assertEquals(5,ids.size)
            // 模拟升级前已生成独立草稿的两条旧任务，沿用真实视频节点及激活流程。
            for (id in ids.slice(2..3)) {
                val run = checkNotNull(repo.dao.run(id))
                val manifest = checkNotNull(repo.manifest(run.manifestJson))
                repo.dao.saveRun(run.copy(manifestJson=PreferenceJson.encode(
                    manifest.copy(unit=manifest.unit!!.copy(evidenceOnly=false)))))
            }
            val runner = PreferenceLearningRunner(repo,videoReader={ v ->
                videos++
                if (videos == 1) throw java.io.IOException("模拟中断")
                VideoFinding("动态依据${v.single?.title.orEmpty()}","学习",emptyMap(),
                    listOf(com.blitz.downloader.llm.providers.VideoMoment(v.clips.keys.first(),500L,"停稳")),0,OpenAiUsage("fixture"))
            })
            suspend fun execute(id: String, retry: Boolean = false) = runner.run(id,retry,{false}) { _,_,_ -> }
            ids.forEach { execute(it) }
            val dao = repo.dao
            val runs = ids.map { checkNotNull(dao.run(it)) }
            assertEquals(runs.map { it.lastError }.toString(),listOf("FAILED","READY_FOR_REVIEW","FAILED","READY_FOR_REVIEW","FAILED"),runs.map { it.status })
            assertEquals(0,merges)
            assertTrue(runs.last().lastError.orEmpty().contains("尚未完成"))
            assertTrue(runs.first().lastError.orEmpty().contains("来源节点"))
            assertTrue(dao.diagnostics(ids.first()).single().contains("input_tokens"))
            assertFalse(dao.diagnostics(ids[1]).single().contains("不应记录"))
            suspend fun approve(id: String): Long {
                val draft = dao.usableProfiles().single { it.runId == id && it.status == "DRAFT" }
                val rule = repo.review(draft.version)!!.rules.single()
                repo.editRule(draft.version,rule.scopeKey,PreferenceRuleOverride(reviewed=true))
                assertTrue(repo.activate(draft.version))
                return draft.version
            }
            val firstPicture = approve(ids[1])
            approve(ids[3])
            execute(ids[2])
            assertEquals(2,videos)
            execute(ids[2],true)
            approve(ids[2])
            execute(ids[0],true)
            approve(ids[0])
            assertEquals(listOf(2,1,3),listOf(history,pictures,videos))
            assertEquals(4,dao.activeProfiles().size)
            suspend fun context() = checkNotNull(repo.context("another",db.tagDao().getAllEntities(),emptySet(),emptySet()))
            assertTrue(context().text.contains("判断标准"))
            assertEquals("图文依据1",context().thresholdRules.values.single())
            assertTrue(context().videoRules.values.single().contains("优秀案例"))
            db.aiReferenceDao().setExcluded(listOf("ordinary"),true,2)
            assertEquals(0,repo.overview().cases)
            val pictureOnly = planner.preview(setOf(StudyKind.PICTURES),emptySet())
            assertNull(pictureOnly.history)
            assertTrue(pictureOnly.videos.isEmpty())
            val next = planner.confirm(pictureOnly,setOf(901L),emptyList()).single()
            execute(next)
            approve(next)
            assertEquals("图文依据2",context().thresholdRules.values.single())
            assertTrue(repo.activate(firstPicture))
            assertEquals("图文依据1",context().thresholdRules.values.single())
            assertTrue(context().videoRules.isNotEmpty())
            assertEquals(3,dao.activeProfiles().size)
            val onlyVideo = planner.preview(setOf(StudyKind.VIDEO),emptySet())
            assertTrue(onlyVideo.pictures.isEmpty() && onlyVideo.history == null)
            assertEquals(3,onlyVideo.videos.single().samples.size)
            assertEquals(listOf(2,2,3),listOf(history,pictures,videos))
            val previous = context().videoRules
            execute(ids.last())
            assertTrue(dao.hasUncertainNode(ids.last()))
            assertEquals(previous,context().videoRules)
            execute(ids.last(),true)
            assertEquals(2,merges)
            assertEquals(previous,context().videoRules)
            val firstSummary = approve(ids.last())
            assertEquals("综合判断2",context().videoRules.values.single())
            assertEquals("图文依据1",context().thresholdRules.values.single())
            assertTrue(repo.context("extra",db.tagDao().getAllEntities(),emptySet(),emptySet())!!.videoRules.isEmpty())
            val review = repo.review(firstSummary)!!
            assertTrue(review.videoDetails.values.single().contains("动态依据优秀案例"))
            assertEquals(2,review.rules.single().sourceNodeIds.size)
            assertEquals("停稳",repo.videos.learned(ids[3]).values.single().frames.single().reason)
            val fusion = ThresholdFusion(repo)
            val fusionOption = fusion.options().getValue(901L)
            val job = fusion.enqueue(fusionOption)
            execute(job)
            assertTrue(dao.hasUncertainNode(job))
            assertTrue(context().fusedRules.isEmpty())
            execute(job,true)
            assertTrue(context().fusedRules.isEmpty())
            val fused = approve(job)
            assertEquals(fused,fusion.options().getValue(901L).existing)
            assertTrue(runCatching { fusion.enqueue(fusionOption) }.isFailure)
            val joined = context()
            assertEquals("融合正文",joined.fusedRules.values.single())
            assertEquals("图文依据1",joined.thresholdRules.values.single())
            assertEquals("综合判断2",joined.videoRules.values.single())
            val originals = TagThresholdSuggestionLoader(c,db).load("another",db.tagDao().getAllEntities(),joined,true)
            assertEquals("图文依据1", originals.single().preferenceRule)
            assertEquals("融合正文",OpenAiThresholdFrames.enhance(c,db,originals,joined).single().preferenceRule)
            assertTrue(repo.context("extra",db.tagDao().getAllEntities(),emptySet(),emptySet())!!.fusedRules.isEmpty())
            assertEquals(setOf(firstPicture,firstSummary),repo.review(fused)!!.fusionSources.keys)
            repo.withdrawFusion(fused)
            assertTrue(context().fusedRules.isEmpty())
            assertTrue(repo.activate(fused))
            assertEquals(listOf(2,2,3,2,2),listOf(history,pictures,videos,merges,fusions))
            val disabled = repo.copyAsDraft(firstSummary)
            repo.editRule(disabled,review.rules.single().scopeKey,PreferenceRuleOverride(enabled=false))
            assertTrue(repo.activate(disabled))
            assertTrue(context().videoRules.isEmpty())
            assertTrue(context().fusedRules.isEmpty())
            assertFalse(repo.activate(fused))
            assertTrue(repo.activate(firstSummary))
            assertTrue(context().fusedRules.isNotEmpty())
            val old = planner.preview(setOf(StudyKind.VIDEO),emptySet(),true)
            val textOnly = planner.confirm(old,emptySet(),emptyList(),setOf(901L)).single()
            execute(textOnly)
            val nextSummary = approve(textOnly)
            assertEquals("综合判断3",context().videoRules.values.single())
            assertTrue(context().fusedRules.isEmpty())
            assertEquals(3,videos)
            assertTrue(repo.activate(firstSummary))
            assertEquals("综合判断2",context().videoRules.values.single())
            repo.restoreIndividual(firstSummary)
            assertEquals(previous,context().videoRules)
            assertTrue(repo.activate(nextSummary))
            val fresh = planner.preview(setOf(StudyKind.VIDEO),emptySet())
            val newIds = planner.confirm(fresh,emptySet(),listOf(selected.last()))
            assertEquals(2,newIds.size)
            newIds.forEach { execute(it) }
            assertEquals("EVIDENCE_READY",dao.runStatus(newIds.first()))
            assertEquals("READY_FOR_REVIEW",dao.runStatus(newIds.last()))
            assertEquals(4,videos)
            assertEquals(4,merges)
            assertEquals("综合判断3",context().videoRules.values.single())
            db.tagThresholdDao().saveExamples(TagThresholdExamples(901,"upper","修改了理由","lower","仅有片刻"))
            assertTrue(context().videoRules.isEmpty())
            assertFalse(repo.activate(firstSummary))
            val task = checkNotNull(dao.run(ids[3]))
            dao.saveRun(task.copy(status="STALE"))
            assertEquals(0,dao.dismissExpired(job))
            assertEquals(1,dao.dismissExpired(task.runId))
            assertEquals("停稳",repo.videos.learned(task.runId).values.single().frames.single().reason)
            assertEquals(0,dao.dismissExpired(null))

            // 沿用原测试的隔离库和合成视频。多批图文、视频分别只生成一版草稿。
            val library = TagThresholdRepository(c,db,tags)
            val extras = (1..10).map { i ->
                val sample = "more-$i"
                val file = files[i%2]
                db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId=sample,downloadType="post",
                    userName="测试",desc="补充",filePath=file.path))
                tags.addTag(sample,"属性")
                if (i <= 5) tags.addTag(sample,"夯")
                ThresholdFrameChoice(c,901,sample,file).select(500)
                ThresholdReference(sample,if (i%2 == 0) "" else ThresholdBasis.OVERALL_VALUE)
            }
            library.saveExamples(TagThresholdExamples(901,"upper","","lower",ThresholdBasis.OVERALL_VALUE),
                listOf(ThresholdReference("extra","")),ThresholdSupplements(extras.take(5),extras.drop(5)))
            assertEquals(10,library.supplements(901).all.size)
            assertEquals(ThresholdBasis.OVERALL_VALUE,library.examples(901)!!.lowerReason)
            val large = planner.preview(setOf(StudyKind.PICTURES,StudyKind.VIDEO),emptySet())
            assertEquals(2,large.pictures.single().batches)
            val all = large.videos.single()
            assertEquals(13,all.samples.size)
            val tasks = planner.confirm(large,setOf(901L),all.selected(all.samples.map { it.selectionKey(901) }.toSet()))
            execute(tasks.first())
            assertEquals("FAILED",dao.runStatus(tasks.first()))
            assertEquals(13,seen.size)
            execute(tasks.first(),true)
            assertEquals(4,pictures)
            approve(tasks.first())
            tasks.drop(1).forEach { execute(it) }
            assertEquals(dao.run(tasks.last())?.lastError,"READY_FOR_REVIEW",dao.runStatus(tasks.last()))
            approve(tasks.last())
            assertEquals(3,rollups)
            assertEquals("分批归纳",context().videoRules.values.single())
            assertEquals("分批归纳",context().thresholdRules.values.single())
        } finally {
            AppSettings.setOpenAiConfig(c,"","gpt-6.1-terra")
            AppSettings.setAiSuggestionEnabled(c,false)
            db.close()
            files.forEach { it.delete() }
        }
    }
}
