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

class RuleUpdateTest {
    @Test fun regenerateWithNoVideoCallsAndApplyAllOrNone() = exercise(901L)
    @Test fun compositeRulesReuseObservationsWithoutOrdinaryThresholds() = exercise(CompositeScope.KEY)
    @Test fun leadRuleCanLearnAndFuseIndependently() = exercise(CompositeScope.forLead(901))

    private fun exercise(scopeId:Long) = runBlocking {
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
            val prefs = VideoSettings.prefs(c)
            prefs.edit().putBoolean("multi",false).commit()
            val calls = mutableListOf<PreferenceLearningRequest>()
            var videos = 0
            var insufficient = false
            val fake = object : LlmProvider by base {
                override val providerId = "openai"
                override suspend fun learnPreference(request: PreferenceLearningRequest): Result<PreferenceLearningResponse> {
                    calls += request
                    val refs = when {
                        request.thresholdFusion -> listOf("P","V")
                        request.videoSynthesis || request.thresholdRollup -> request.evidenceLabels.keys.toList()
                        else -> listOf(request.input.substringBefore("\n").substringAfter("="))
                    }
                    val body = when {
                        request.thresholdFusion -> "新版融合"
                        request.videoSynthesis -> "新版综合"
                        request.pictureCalibration -> "文字校准"
                        else -> "旧图文观察"
                    }
                    return Result.success(PreferenceLearningResponse(
                        listOf(PreferenceRule("threshold",listOf(scopeId,902L),body,emptyList(),emptyList(),emptyList(),
                            emptyList(),refs,emptyList(),insufficient && request.videoSynthesis,
                            analysis = if (calls.size == 1 && !request.pictureCalibration && !request.visualEnhancement) null else
                                AestheticAnalysis("仅报告可见的差异","共同表现","组合",emptyList(),"限制",
                                    visualCount = if (request.visualEnhancement) request.images.size else 0))),
                        LlmResponseDiagnostics("","{}")))
                }
            }
            val repo = AiPreferenceRepository(c,db) { listOf(fake) }
            val tags = VideoTagRepository(c,db)
            db.tagDao().insert(TagEntity("属性",id=901))
            db.tagDao().insert(TagEntity("夯",id=902))
            listOf("upper","lower").forEachIndexed { i,id ->
                db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId=id,downloadType="post",
                    userName="测试",desc="历史私有文本",filePath=files[i%2].path))
                if(scopeId>0) tags.addTag(id,"属性")
                ThresholdFrameChoice(c,scopeId,id,files[i]).select(500)
            }
            val main = TagThresholdExamples(scopeId,"upper","原理由","lower","旧理由")
            db.tagThresholdDao().saveExamples(main)
            val planner = StudyPlanner(repo)
            val updates = RuleUpdates(repo)
            val runner = PreferenceLearningRunner(repo,videoReader={
                videos++
                val single = it.single
                VideoFinding("旧动态判断","学习",emptyMap(),emptyList(),0,OpenAiUsage("fixture"),
                    if (single == null) mapOf("upper" to "上侧动作","lower" to "下侧动作") else mapOf(single.role to "补充线索"))
            })
            suspend fun execute(id:String) = runner.run(id,false,{false}) { _,_,_ -> }
            val one = setOf(scopeId)
            val initial = planner.preview(setOf(StudyKind.PICTURES,StudyKind.VIDEO),emptySet())
            val old = planner.confirm(initial,one,listOf(initial.videos.single().plan!!))
            old.forEach { execute(it) }
            for (row in repo.dao.usableProfiles()) assertTrue(repo.activate(row.version))
            val before = repo.dao.activeProfiles().map { it.version }
            assertEquals(2,before.size)
            val library = TagThresholdRepository(c,db,tags)
            val originalPair = initial.videos.single().plan!!.pair
            val chosen = FramePickRecord(old[1],500L,500L,"上侧动作")
            ApprovedFrames(c,originalPair,"upper").picks = listOf(chosen)
            library.saveExamples(main.copy(lowerReason=ThresholdBasis.overall("自然感")))
            val after = repo.videos.pair(scopeId)
            assertEquals(listOf(chosen),ApprovedFrames(c,after,"upper").picks)
            ApprovedFrames(c,after,"upper").picks = emptyList()
            calls.clear()
            val plan = updates.preview(scopeId,emptySet())
            assertNotNull(plan.update!!.pictureSource)
            assertTrue(plan.existing.getValue(scopeId).single().revised)
            val queue = planner.confirm(plan,one,emptyList(),one)
            assertEquals(3,queue.size)
            assertTrue(runCatching { planner.confirm(plan,one,emptyList(),one) }.isFailure)
            queue.forEach { execute(it) }
            assertEquals(queue.map { repo.dao.run(it)?.lastError }.toString(),3,calls.size)
            assertTrue(calls.first().pictureCalibration && calls.last().thresholdFusion)
            assertTrue(calls.all { it.images.isEmpty() && it.input.contains("自然感") })
            assertTrue(calls[1].input.contains("上侧动作") && !calls[1].input.contains("旧动态判断"))
            assertEquals(before,repo.dao.activeProfiles().map { it.version })
            val fused = repo.dao.usableProfiles().single { it.runId == queue.last() }
            val summary = repo.dao.usableProfiles().single { it.runId == queue[1] }
            assertTrue(repo.review(fused.version)!!.staleThresholdKeys.isEmpty())
            val scope = "threshold:$scopeId,902"
            repo.editRule(summary.version,scope,PreferenceRuleOverride(text="变更"))
            assertFalse(repo.activate(fused.version))
            assertNull(updates.existing(plan.update!!.key))
            assertEquals(before,repo.dao.activeProfiles().map { it.version })
            repo.editRule(summary.version,scope,PreferenceRuleOverride())
            assertTrue(repo.activate(fused.version))
            assertEquals(3,repo.dao.activeProfiles().size)
            assertEquals("新版融合", repo.context("other",db.tagDao().getAllEntities(),emptySet(),emptySet())!!.fusedRules.values.single())
            assertTrue(calls.last().input.contains("仅报告可见的差异"))
            assertEquals("仅报告可见的差异",repo.review(fused.version)!!.rules.single().analysis!!.comparison)
            val merge = planner.preview(setOf(StudyKind.VIDEO),emptySet(),true,scopeId)
            val active = repo.dao.activeProfiles().map { it.version }
            calls.clear()
            execute(planner.confirm(merge,emptySet(),emptyList(),one).single())
            assertTrue(calls.single().images.isEmpty())
            val preview = planner.previewVisual(merge,one)
            assertTrue(preview.errors.toString(),preview.errors.isEmpty())
            val images = preview.plans.getValue(scopeId)
            assertEquals(2,images.labels.size)
            assertTrue(runCatching {
                planner.confirm(merge,emptySet(),emptyList(),one,visuals=mapOf(scopeId to images.copy(hash="changed")))
            }.isFailure)
            val enhanced = planner.confirm(merge,emptySet(),emptyList(),one,visuals=preview.plans).single()
            execute(enhanced)
            assertEquals(2,calls.size)
            assertTrue(calls.last().visualEnhancement)
            assertEquals(setOf("upper","lower"),calls.last().images.map { it.second.source }.toSet())
            assertEquals(1,videos)
            assertEquals(active,repo.dao.activeProfiles().map { it.version })
            val draft = repo.dao.usableProfiles().single { it.runId == enhanced }
            assertEquals(2,repo.review(draft.version)!!.rules.single().analysis!!.visualCount)
            if (scopeId==CompositeScope.KEY) {
                val leadScope=CompositeScope.forLead(901)
                files.forEachIndexed { i,file ->
                    ThresholdFrameChoice(c,leadScope,if(i==0) "upper" else "lower",file).select(500)
                }
                library.saveExamples(main.copy(tagId=leadScope))
                val isolated=updates.preview(leadScope,emptySet())
                assertTrue(isolated.update!!.ready)
                assertEquals(2,isolated.existing.getValue(leadScope).size)
                val inherited=VideoSynthesis(repo).results(SynthesisPlan(isolated.existing.getValue(leadScope),isolated.common))!!
                assertTrue(inherited.all { it.rule.isBlank() && !it.observations.isNullOrEmpty() })
                assertEquals("新版融合",repo.context("other",db.tagDao().getAllEntities(),emptySet(),emptySet())!!.fusedRules.values.single())
                assertEquals(1,videos)
            }
            val duplicate = repo.copyAsDraft(summary.version)
            assertNull(repo.manifest(repo.dao.profile(duplicate)!!.manifestJson)!!.unit!!.updateKey)
            assertEquals(queue.last(),updates.preview(scopeId,emptySet()).update!!.previousRun)
            // 模拟已有旧节点未记录独立观察。依据不足时必须先人工核查，不能自动重学或带入旧融合版。
            val node = db.thresholdVideoDao().nodes(old[1]).single()
            val finding = PreferenceJson.decode<VideoFinding>(node.outputJson!!)!!
            repo.dao.saveNode(node.copy(outputJson=PreferenceJson.encode(finding.copy(observations=null))))
            library.saveExamples(main.copy(upperReason="关注纹理"))
            val next = updates.preview(scopeId,emptySet())
            assertTrue(next.existing.getValue(scopeId).single().historical)
            val retry = planner.confirm(next,one,emptyList(),one)
            insufficient = true
            calls.clear()
            retry.forEach { execute(it) }
            assertEquals(2,calls.size)
            assertTrue(calls.last().input.contains("historicalConclusion"))
            assertEquals("FAILED",repo.dao.runStatus(retry.last()))
            val waiting = repo.dao.usableProfiles().single { it.runId == retry[1] }
            repo.editRule(waiting.version,scope,PreferenceRuleOverride(reviewed=true))
            execute(retry.last())
            assertEquals("READY_FOR_REVIEW",repo.dao.runStatus(retry.last()))
            assertEquals(3,calls.size)
            assertEquals(1,videos)
            if (scopeId == 901L) {
                // 七份结果分两批。复用已验证的主样例，增强图片只跟随最终汇总。
                repo.dao.saveNode(node)
                insufficient = false
                val refs = (1..6).map { i ->
                    val id = "extra-$i"
                    db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId=id,downloadType="post",
                        userName="测试",desc="补充",filePath=files[i%2].path))
                    tags.addTag(id,"属性")
                    ThresholdFrameChoice(c,scopeId,id,files[i%2]).select(500)
                    TagThresholdLearningExample(scopeId,id,if (i%2==1) "UPPER_EXTRA" else "LOWER_EXTRA",i%2==1,"")
                }
                db.tagThresholdDao().saveLearningExamples(refs)
                val more = planner.preview(setOf(StudyKind.VIDEO),emptySet(),onlyTag=scopeId)
                val option = more.videos.single()
                val extra = option.samples.filterNot { it.main }.map { option.plan!!.copy(single=it) }
                assertEquals(6,extra.size)
                planner.confirm(more,emptySet(),extra).dropLast(1).forEach { execute(it) }
                val all = planner.preview(setOf(StudyKind.VIDEO),emptySet(),true,scopeId)
                assertEquals(7,all.existing.getValue(scopeId).size)
                calls.clear()
                val pics = planner.previewVisual(all,one)
                val job = planner.confirm(all,emptySet(),emptyList(),one,visuals=pics.plans).single()
                execute(job)
                assertEquals(repo.dao.run(job)?.lastError, "READY_FOR_REVIEW",repo.dao.runStatus(job))
                assertEquals(3,calls.size)
                assertTrue(calls.take(2).all { it.partialVideo && it.images.isEmpty() })
                assertTrue(calls.last().thresholdRollup && calls.last().visualEnhancement)
                assertTrue(calls.last().input.contains("上侧动作") && calls.last().input.contains("仅报告可见的差异"))
                assertEquals(7,videos)
            }
        } finally {
            VideoSettings.prefs(c).edit().remove("multi").commit()
            AppSettings.setOpenAiConfig(c,"","gpt-6.1-terra")
            AppSettings.setAiSuggestionEnabled(c,false)
            db.close()
            files.forEach { it.delete() }
        }
    }
}
