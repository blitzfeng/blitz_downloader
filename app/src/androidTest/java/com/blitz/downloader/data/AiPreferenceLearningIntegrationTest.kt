package com.blitz.downloader.data

import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.blitz.downloader.data.db.AppDatabase
import com.blitz.downloader.data.db.AiPreferenceRuleProfileEntity
import com.blitz.downloader.data.db.DownloadedVideoEntity
import com.blitz.downloader.data.db.TagEntity
import com.blitz.downloader.data.db.TagThresholdExamples
import com.blitz.downloader.llm.*
import com.blitz.downloader.model.*
import com.google.gson.JsonParser
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AiPreferenceLearningIntegrationTest {
    @Test
    fun deletingTheOnlyArchivedVersionKeepsOldLegacySummaryInactive() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val repo = AiPreferenceRepository(context, db)
            val legacy = AiPreferenceRuleProfileEntity(
                status = "LEGACY", runId = null, rulesJson = "旧偏好摘要", manifestJson = "{}",
                overridesJson = "{}", coverageJson = "{}", createdAtMillis = 1, activatedAtMillis = null,
            )
            val legacyVersion = repo.dao.saveProfile(legacy)
            val archivedVersion = repo.dao.saveProfile(legacy.copy(
                status = "ARCHIVED", runId = "fixture-archive", activatedAtMillis = 2,
            ))
            val draftVersion = repo.dao.saveProfile(legacy.copy(status = "DRAFT", runId = "fixture-draft"))
            assertFalse(repo.deleteArchived(legacyVersion))
            assertFalse(repo.deleteArchived(draftVersion))
            assertNull(repo.compatibleLegacySummary())
            assertTrue(repo.deleteArchived(archivedVersion))
            assertFalse(repo.deleteArchived(archivedVersion))
            assertFalse(repo.activate(archivedVersion))
            assertNull(repo.review(archivedVersion))
            assertNull(repo.dao.lastActivated())
            assertNull(repo.compatibleLegacySummary())
            assertNotNull(repo.review(draftVersion))
        } finally { db.close() }
    }

    private class FakeProvider(private val scope: String = "tag", private val tagIds: List<Long> = listOf(901)) : LlmProvider {
        override val providerId = "fake"
        override val modelId = "fixture"
        var calls = 0
        var failAt = 2
        var suspendAt = -1
        var mergeFailure: LlmResponseException? = null
        var mergeRepresentatives = emptyList<String>()
        var extractionInput: String? = null
        val requestStarted = CompletableDeferred<Unit>()
        override suspend fun generateTagSuggestion(request: TagSuggestionRequest): Result<TagSuggestionResponse> =
            error("测试不执行日常分析")
        override suspend fun summarizePreference(request: PreferenceSummaryRequest): Result<String> =
            error("禁止自动摘要")
        override suspend fun testConnection(): Result<String> = Result.success("fixture")

        override suspend fun learnPreference(request: PreferenceLearningRequest): Result<PreferenceLearningResponse> {
            calls++
            if (!request.merging) extractionInput = request.input
            if (calls == suspendAt) {
                requestStarted.complete(Unit)
                awaitCancellation()
            }
            if (calls == failAt) return Result.failure(IOException("模拟网络中断"))
            if (request.merging) mergeFailure?.let { return Result.failure(it) }
            val input = JsonParser.parseString(request.input).asJsonObject
            val source = input.get("sourceNodeId")?.asString?.let(::listOf)
                ?: input.getAsJsonArray("children").map { it.asJsonObject.get("nodeId").asString }
            val parts = input.getAsJsonArray("cases")?.map { it.asJsonObject }.orEmpty()
            val cases = parts.filter { part ->
                scope != "threshold" || (part.has("thresholdDecisions") &&
                    part.getAsJsonArray("currentTagIds").map { it.asLong } == tagIds.sorted())
            }.map { it.get("caseId").asString }
            val representatives = if (request.merging) mergeRepresentatives
                else cases.distinct().take(PreferenceLearningPolicy.MAX_REPRESENTATIVES)
            return Result.success(PreferenceLearningResponse(
                listOf(PreferenceRule(scope, tagIds, "判断标准", listOf("支持"), listOf("拒绝"),
                    listOf("替换"), listOf("共存"), source, representatives, insufficientEvidence = true)),
                LlmResponseDiagnostics("", """{"input_tokens":10}"""),
            ))
        }
    }

    @Test
    fun thresholdRuleLearnsFromOptionalExamplesAndAppliesOnlyAfterApproval() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val repo = AiPreferenceRepository(context, db)
            val tags = VideoTagRepository(context, db)
            db.tagDao().insert(TagEntity("纯欲", id = 901))
            db.tagDao().insert(TagEntity("夯", id = 902))
            for (id in listOf("upper", "lower", "excellent", "unreviewed")) {
                db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId = id, downloadType = "post", userName = "测试"))
                tags.addTag(id, "纯欲")
            }
            db.tagThresholdDao().saveExamples(com.blitz.downloader.data.db.TagThresholdExamples(901, "upper", "刚够", "lower", "略弱"))
            val sample = com.blitz.downloader.data.db.TagThresholdLearningExample(901, "excellent", "EXCELLENT", true, "表现稳定")
            db.tagThresholdDao().saveLearningExamples(listOf(sample))
            val fake = FakeProvider("threshold", listOf(901, 902)).apply { failAt = -1 }
            val plan = repo.createPlan(listOf(PreferenceProvider(fake.providerId, fake.modelId)))
            assertEquals(3, plan.cases)
            PreferenceLearningRunner(repo) { listOf(fake) }.run(plan.id, false, { false }) { _, _, _ -> }
            val completed = checkNotNull(repo.dao.run(plan.id))
            assertEquals(completed.lastError, "READY_FOR_REVIEW", completed.status)
            val draft = repo.dao.usableProfiles().single()
            val review = repo.review(draft.version)!!
            val rule = review.rules.single()
            val coverage = review.coverage.getValue(rule.scopeKey)
            assertEquals("threshold:901,902", rule.scopeKey)
            assertEquals(setOf("upper", "excellent"), coverage.positiveIds.toSet())
            assertEquals(listOf("lower"), coverage.negativeIds)
            assertNull(repo.thresholdRule(901, 902))
            val edit = PreferenceRuleContent("表现突出才达标", positiveSignals = listOf("稳定呈现"), negativeSignals = listOf("偶尔出现"))
            repo.editRule(draft.version, rule.scopeKey, PreferenceRuleOverride(reviewed = true, content = edit))
            assertNull(repo.thresholdRule(901, 902))
            assertTrue(repo.activate(draft.version))
            assertEquals(edit.body, repo.thresholdRule(901, 902))
            assertNull(repo.thresholdRule(902, 903))
            val next = repo.createPlan(listOf(PreferenceProvider(fake.providerId, fake.modelId)))
            val manifest = repo.manifest(checkNotNull(repo.dao.run(next.id)).manifestJson)
            assertEquals(edit, manifest?.overrides?.get(rule.scopeKey)?.content)
            db.tagThresholdDao().deleteExcellent(901)
            assertNull(repo.thresholdRule(901, 902))
            assertEquals(draft.version, repo.overview().activeVersion)
        } finally { db.close() }
    }

    @Test
    fun updatingOneThresholdKeepsOrdinaryAndOtherThresholdRulesAndRecoversVerifiedLegacyVersion() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val localVideo = File.createTempFile("preference-threshold-", ".mp4", context.cacheDir)
        try {
            val repo = AiPreferenceRepository(context, db)
            val tags = VideoTagRepository(context, db)
            val thresholds = TagThresholdRepository(context, db, tags)
            db.tagDao().insert(TagEntity("纯欲", id = 901))
            db.tagDao().insert(TagEntity("夯", id = 902))
            db.tagDao().insert(TagEntity("甜妹", id = 903))
            for (id in listOf("upper", "lower", "revised", "ordinary")) {
                db.downloadedVideoDao().insert(DownloadedVideoEntity(
                    awemeId = id, downloadType = "post", userName = "测试", filePath = localVideo.absolutePath,
                ))
                tags.addTag(id, "纯欲")
                if (id in setOf("upper", "lower")) tags.addTag(id, "甜妹")
                if (id in setOf("upper", "revised")) tags.addTag(id, "夯")
            }
            tags.addTagsAsUserEdit(listOf("ordinary"), listOf("甜妹"))
            val original = TagThresholdExamples(901, "upper", "原达标理由", "lower", "略低理由")
            thresholds.saveExamples(original)
            thresholds.saveExamples(TagThresholdExamples(903, "upper", "甜妹达标", "lower", "甜妹略低"))
            val fake = FakeProvider("threshold", listOf(901, 902)).apply { failAt = -1 }
            val providers = listOf(PreferenceProvider(fake.providerId, fake.modelId))
            val plan = repo.createPlan(providers)
            assertEquals(3, plan.cases)
            PreferenceLearningRunner(repo) { listOf(fake) }.run(plan.id, false, { false }) { _, _, _ -> }
            val draft = repo.dao.usableProfiles().single()
            val pureThreshold = checkNotNull(repo.review(draft.version)).rules.single()
            val ordinary = pureThreshold.copy(scope = "tag", tagIds = listOf(901), criteria = "纯欲普通规则", insufficientEvidence = false)
            val sweetThreshold = pureThreshold.copy(tagIds = listOf(902, 903), criteria = "甜妹门槛规则", insufficientEvidence = false)
            val rules = PreferenceJson.encode(listOf(ordinary, pureThreshold, sweetThreshold))
            repo.dao.saveProfile(draft.copy(rulesJson = rules))
            repo.editRule(draft.version, pureThreshold.scopeKey, PreferenceRuleOverride(reviewed = true))
            assertTrue(repo.activate(draft.version))
            val legacyManifest = checkNotNull(repo.manifest(checkNotNull(repo.dao.run(plan.id)).manifestJson))
                .copy(thresholdReferenceHashes = null)
            val legacy = draft.copy(version = 0, status = "INVALID", rulesJson = rules,
                manifestJson = PreferenceJson.encode(legacyManifest), activatedAtMillis = 1)
            val legacyVersion = repo.dao.saveProfile(legacy)
            val pending = repo.createPlan(providers)

            val revised = original.copy(upperVideoId = "revised", upperReason = "新的达标理由")
            thresholds.saveExamples(revised)
            assertEquals(revised, thresholds.examples(901))
            assertEquals("STALE", repo.dao.run(pending.id)?.status)
            assertEquals(draft.version, repo.overview().activeVersion)
            assertEquals(setOf(pureThreshold.scopeKey), repo.review(draft.version)?.staleThresholdKeys)
            assertNull(repo.thresholdRule(901, 902))
            assertEquals(sweetThreshold.body, repo.thresholdRule(903, 902))
            val active = checkNotNull(repo.context("new", db.tagDao().getAllEntities(), emptySet(), emptySet()))
            assertTrue(active.text.contains("纯欲普通规则"))
            assertEquals(mapOf(sweetThreshold.tagIds to sweetThreshold.body), active.thresholdRules)

            assertTrue(repo.recoverThresholdOnlyVersion(legacyVersion))
            assertEquals("ARCHIVED", repo.dao.profile(legacyVersion)?.status)
            assertEquals(draft.version, repo.dao.active()?.version)
            assertTrue(repo.activate(legacyVersion))
            assertNull(repo.thresholdRule(901, 902))
            assertEquals(sweetThreshold.body, repo.thresholdRule(903, 902))

            tags.addTag("revised", "甜妹")
            thresholds.saveExamples(TagThresholdExamples(903, "upper", "甜妹达标", "lower", "甜妹略低"),
                supplements = ThresholdSupplements(upper = listOf(ThresholdReference("revised", "另一种甜笑达标"))))
            assertNull(repo.thresholdRule(903, 902))
            assertEquals(legacyVersion, repo.overview().activeVersion)

            val unsafeVersion = repo.dao.saveProfile(legacy)
            tags.setTagsAsUserEdit("ordinary", listOf("纯欲"))
            assertFalse(repo.recoverThresholdOnlyVersion(unsafeVersion))
            assertNull(repo.overview().activeVersion)
        } finally {
            db.close()
            localVideo.delete()
        }
    }

    @Test
    fun localOperationKeepsOtherSourcesAndTracksTagSemantics() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val repo = AiPreferenceRepository(context, db)
            val tagRepo = VideoTagRepository(context, db)
            val id = "source-fixture"
            db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId = id, downloadType = "post", userName = "测试作者"))
            db.tagDao().insert(TagEntity("收藏夹", id = 901))
            db.tagDao().insert(TagEntity("人工", id = 902))
            db.tagDao().insert(TagEntity("跳过", id = 903))
            tagRepo.ensureCollectFolderTagLinked(id, "收藏夹")
            tagRepo.addTagsAsUserEdit(listOf(id), listOf("人工"))
            tagRepo.setTagsAsUserEdit(id, listOf("收藏夹", "人工"))
            val initial = checkNotNull(repo.dao.findCase(id))
            val decisions = PreferenceJson.decisions(initial.judgmentsJson).associateBy { it.tagId }
            assertEquals(PreferenceSource.AUTO_EXISTING, decisions[901]?.source)
            assertEquals(PreferenceSource.HUMAN_ADD, decisions[902]?.source)
            assertEquals(1, repo.overview().positive)

            val skipped = mapOf("跳过" to (PreferenceJudgment.UNKNOWN to PreferenceSource.SKIPPED))
            db.withTransaction { repo.cases.update(id, skipped) }
            val beforeUndo = checkNotNull(repo.dao.findCase(id))
            db.withTransaction { repo.cases.update(id, skipped, forceRevision = true) }
            assertEquals(beforeUndo.revision + 1, repo.dao.findCase(id)?.revision)
            assertEquals(0, repo.overview().negative)

            val plan = repo.createPlan(listOf(PreferenceProvider("fake", "fixture")))
            tagRepo.renameTag("人工", "改名")
            val manifest = checkNotNull(repo.manifest(checkNotNull(repo.dao.run(plan.id)).manifestJson))
            assertTrue(repo.cases.compatible(manifest, db.tagDao().getAllEntities()))
            tagRepo.setTagDescription("改名", "修改标签定义")
            assertEquals("STALE", repo.dao.run(plan.id)?.status)
        } finally { db.close() }
    }

    @Test
    fun interruptionKeepsCompletedLeafAndResendsOnlyAfterConfirmation() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val repo = AiPreferenceRepository(context, db)
            val tagRepo = VideoTagRepository(context, db)
            db.tagDao().insert(TagEntity("测试标签", id = 901))
            for (number in 1..9) {
                val id = "interrupt-$number"
                db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId = id, downloadType = "post", userName = "测试"))
                tagRepo.addTagsAsUserEdit(listOf(id), listOf("测试标签"))
            }
            val fake = FakeProvider().apply { failAt = -1; suspendAt = 2 }
            val plan = repo.createPlan(listOf(PreferenceProvider(fake.providerId, fake.modelId)))
            val runner = PreferenceLearningRunner(repo) { listOf(fake) }
            val work = launch { runner.run(plan.id, false, { false }) { _, _, _ -> } }
            withTimeout(8_000) { fake.requestStarted.await() }
            work.cancelAndJoin()

            assertEquals("INTERRUPTED", repo.dao.run(plan.id)?.status)
            assertEquals(1, repo.dao.run(plan.id)?.completedNodeCount)
            assertTrue(repo.hasUncertainNode(plan.id))
            val completed = repo.dao.nodes(plan.id).single { it.status == "SUCCEEDED" }
            assertNull(repo.dao.active())

            runner.run(plan.id, false, { false }) { _, _, _ -> }
            assertEquals(2, fake.calls)
            runner.run(plan.id, true, { false }) { _, _, _ -> }
            assertEquals(4, fake.calls) // 两个首次尝试，仅重试第二批，然后合并。
            assertEquals("READY_FOR_REVIEW", repo.dao.run(plan.id)?.status)
            assertEquals(completed, repo.dao.nodes(plan.id).single { it.nodeId == completed.nodeId })
            assertFalse(repo.hasUncertainNode(plan.id))
        } finally { db.close() }
    }

    @Test
    fun excludedTagsDropOnlyTheirLearningJudgmentsAndHistoricalExamples() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val repo = AiPreferenceRepository(context, db)
            val tags = VideoTagRepository(context, db)
            val style = "甜妹"
            val wardrobe = "衬衫"
            db.tagDao().insert(TagEntity(style, id = 901))
            db.tagDao().insert(TagEntity(wardrobe, id = 902))
            db.tagDao().insert(TagEntity("夯", id = 903))
            val fixtures = mapOf(
                "mixed" to listOf(style, wardrobe), "wardrobe-only" to listOf(wardrobe), "style-only" to listOf(style),
            )
            for ((id, names) in fixtures) {
                db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId = id, downloadType = "post", userName = "测试"))
                tags.addTagsAsUserEdit(listOf(id), names)
            }
            val mixed = checkNotNull(repo.dao.findCase("mixed"))
            repo.dao.saveCase(mixed.copy(suggestedJson = PreferenceJson.encode(listOf(
                SuggestedTagDetail(901, confidence = 0.9f, coexistingTagIds = listOf(902)),
                SuggestedTagDetail(902, confidence = 0.8f),
            ))))
            db.tagThresholdDao().saveExamples(com.blitz.downloader.data.db.TagThresholdExamples(
                902, "mixed", "刚达标", "wardrobe-only", "略低",
            ))

            val fake = FakeProvider().apply { failAt = 1 }
            val providers = listOf(PreferenceProvider(fake.providerId, fake.modelId))
            val full = repo.createPlan(providers)
            assertEquals(3, full.cases)
            val scoped = repo.createPlan(providers, setOf(902L))
            assertEquals(listOf(wardrobe), scoped.excludedTagNames)
            assertEquals(2, scoped.cases)
            val saved = checkNotNull(repo.dao.run(scoped.id))
            assertEquals(setOf(902L), repo.manifest(saved.manifestJson)?.excludedTagIds)
            val runner = PreferenceLearningRunner(repo) { listOf(fake) }
            runner.run(scoped.id, false, { false }) { _, _, _ -> }
            assertEquals("FAILED", repo.dao.run(scoped.id)?.status)
            val firstInput = checkNotNull(fake.extractionInput)
            runner.run(scoped.id, false, { false }) { _, _, _ -> }
            assertEquals("READY_FOR_REVIEW", repo.dao.run(scoped.id)?.status)
            assertEquals(firstInput, fake.extractionInput)
            val input = JsonParser.parseString(firstInput).asJsonObject
            assertEquals(listOf(901L), input.getAsJsonArray("tags").map { it.asJsonObject.get("id").asLong })
            val parts = checkNotNull(input.getAsJsonArray("cases")) { "计划没有案例列表，实际输入为 $input" }
                .map { it.asJsonObject }
            assertEquals(setOf("mixed", "style-only"), parts.map { it.get("caseId").asString }.toSet())
            assertTrue(parts.none { it.has("thresholdDecisions") })
            for (part in parts) {
                val tagIds = checkNotNull(part.getAsJsonArray("currentTagIds")) { "案例缺少当前标签，实际输入为 $part" }
                assertEquals(listOf(901L), tagIds.map { it.asLong })
            }
            val suggestions = parts.single { it.get("caseId").asString == "mixed" }.getAsJsonObject("originalSuggestions")
            assertEquals(setOf("901"), suggestions.keySet())
            val coexistence = checkNotNull(suggestions.getAsJsonArray("901")) { "建议缺少共存标签列表，实际输入为 $suggestions" }
            assertTrue(coexistence.isEmpty)

            assertEquals("PLANNED", repo.dao.run(full.id)?.status)
            assertEquals(setOf(style, wardrobe), db.videoTagDao().getTagsForVideo("mixed").toSet())
            val draft = repo.dao.usableProfiles().single()
            repo.editRule(draft.version, "tag:901", PreferenceRuleOverride(reviewed = true))
            assertTrue(repo.activate(draft.version))
            val contextForVideo = checkNotNull(repo.context("new-video", db.tagDao().getAllEntities(), setOf(style), emptySet()))
            assertEquals(setOf(style), contextForVideo.examples.flatMap { it.acceptedTagNames }.toSet())
            assertEquals(0, repo.overview().pending)
        } finally { db.close() }
    }

    @Test
    fun mergeFailureShowsSafeReasonAndResumeKeepsExtractedNodes() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val repo = AiPreferenceRepository(context, db)
            val tags = VideoTagRepository(context, db)
            db.tagDao().insert(TagEntity("测试标签", id = 901))
            for (number in 1..9) {
                val id = "merge-diagnostics-$number"
                db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId = id, downloadType = "post", userName = "测试"))
                tags.addTagsAsUserEdit(listOf(id), listOf("测试标签"))
            }
            val detail = "OpenAI 输出达到 token 上限，未完成生成"
            val raw = "模拟响应中的私人文字"
            val fake = FakeProvider().apply {
                failAt = -1
                mergeFailure = LlmResponseException(raw, LlmResponseDiagnostics(raw), failureDetail = detail)
            }
            val plan = repo.createPlan(listOf(PreferenceProvider(fake.providerId, fake.modelId)))
            val runner = PreferenceLearningRunner(repo) { listOf(fake) }
            runner.run(plan.id, false, { false }) { _, _, _ -> }

            val failed = repo.dao.run(plan.id)
            assertEquals("FAILED", failed?.status)
            assertEquals("合并规则失败（fixture）。$detail", failed?.lastError)
            assertEquals(2, failed?.completedNodeCount)
            val diagnostics = repo.dao.nodes(plan.id).single { it.stage == "MERGE" }.diagnosticsJson.orEmpty()
            assertTrue(diagnostics.contains(detail))
            assertFalse(diagnostics.contains(raw))

            fake.mergeFailure = null
            runner.run(plan.id, false, { false }) { _, _, _ -> }
            assertEquals(4, fake.calls)
            assertEquals("READY_FOR_REVIEW", repo.dao.run(plan.id)?.status)
        } finally { db.close() }
    }

    @Test
    fun mergeKeepsHumanCounterexamplesBeyondTheDisplayLimit() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val repo = AiPreferenceRepository(context, db)
            val tags = VideoTagRepository(context, db)
            db.tagDao().insert(TagEntity("测试标签", id = 901))
            val caseIds = (1..9).map { "merge-examples-$it" }
            caseIds.forEach { id ->
                db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId = id, downloadType = "post", userName = "测试"))
                tags.addTagsAsUserEdit(listOf(id), listOf("测试标签"))
            }
            val counterexample = caseIds.last()
            tags.setTagsAsUserEdit(counterexample, emptyList())
            val limit = PreferenceLearningPolicy.MAX_REPRESENTATIVES
            val fake = FakeProvider().apply {
                failAt = -1
                mergeRepresentatives = caseIds.take(limit) + "案例不在输入中"
            }
            val plan = repo.createPlan(listOf(PreferenceProvider(fake.providerId, fake.modelId)))
            val runner = PreferenceLearningRunner(repo) { listOf(fake) }
            runner.run(plan.id, false, { false }) { _, _, _ -> }
            assertEquals("合并结果的来源或规则作用域无效", repo.dao.run(plan.id)?.lastError)
            assertEquals(2, repo.dao.run(plan.id)?.completedNodeCount)
            assertTrue(repo.dao.usableProfiles().isEmpty())

            fake.mergeRepresentatives = caseIds
            runner.run(plan.id, false, { false }) { _, _, _ -> }
            assertEquals(4, fake.calls)
            assertEquals("READY_FOR_REVIEW", repo.dao.run(plan.id)?.status)
            val saved = repo.dao.nodes(plan.id).single { it.stage == "MERGE" }
            val savedRule = JsonParser.parseString(checkNotNull(saved.outputJson)).asJsonObject
                .getAsJsonArray("derived").single().asJsonObject.getAsJsonObject("rule")
            val savedRepresentatives = savedRule.getAsJsonArray("representativeCaseIds").map { it.asString }
            assertEquals(limit, savedRepresentatives.size)
            assertEquals(counterexample, savedRepresentatives.first())
            val review = checkNotNull(repo.review(repo.dao.usableProfiles().single().version))
            val shown = review.rules.single().representativeCaseIds
            val coverage = review.coverage.getValue("tag:901")
            assertEquals(limit, shown.size)
            assertTrue(counterexample in shown)
            assertEquals(listOf(counterexample), coverage.negativeIds)
            assertEquals(caseIds.dropLast(1).toSet(), coverage.positiveIds.toSet())
            assertEquals(caseIds.toSet(), coverage.caseIds.toSet())
        } finally { db.close() }
    }

    @Test
    fun requestTimeoutRecordsFailureAndRequiresConfirmation() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val repo = AiPreferenceRepository(context, db)
            db.tagDao().insert(TagEntity("测试标签", id = 901))
            db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId = "timeout", downloadType = "post", userName = "测试"))
            VideoTagRepository(context, db).addTagsAsUserEdit(listOf("timeout"), listOf("测试标签"))
            val fake = FakeProvider().apply { failAt = -1; suspendAt = 1 }
            val plan = repo.createPlan(listOf(PreferenceProvider(fake.providerId, fake.modelId)))
            val runner = PreferenceLearningRunner(repo, requestTimeoutMillis = 500) { listOf(fake) }
            runner.run(plan.id, false, { false }) { _, _, _ -> }

            val failed = repo.dao.run(plan.id)
            assertEquals("FAILED", failed?.status)
            assertTrue(failed?.lastError.orEmpty().contains("等待 AI 响应超时"))
            assertTrue(repo.hasUncertainNode(plan.id))
            assertTrue(repo.dao.nodes(plan.id).single().diagnosticsJson.orEmpty().contains("RequestTimedOut"))
            runner.run(plan.id, false, { false }) { _, _, _ -> }
            assertEquals(1, fake.calls)
            runner.run(plan.id, true, { false }) { _, _, _ -> }
            assertEquals("READY_FOR_REVIEW", repo.dao.run(plan.id)?.status)
        } finally { db.close() }
    }

    @Test
    fun resumeSkipsSuccessfulLeafAndRequiresReviewBeforeActivation() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val repo = AiPreferenceRepository(context, db)
            val tagRepo = VideoTagRepository(context, db)
            db.tagDao().insert(TagEntity("测试标签", id = 901))
            for (number in 1..105) {
                val video = DownloadedVideoEntity(awemeId = "video-$number", downloadType = "post", userName = "同作者", desc = "同文案")
                db.downloadedVideoDao().insert(video)
                tagRepo.addTagsAsUserEdit(listOf(video.awemeId), listOf("测试标签"))
            }
            val fake = FakeProvider()
            val plan = repo.createPlan(listOf(PreferenceProvider(fake.providerId, fake.modelId)))
            assertEquals(105, plan.cases)
            assertEquals(14, plan.leaves)
            db.downloadedVideoDao().insert(DownloadedVideoEntity(awemeId = "unrelated", downloadType = "post", userName = "新作者"))
            tagRepo.addTagsAsUserEdit(listOf("unrelated"), listOf("测试标签"))
            assertEquals("PLANNED", repo.dao.run(plan.id)?.status)
            val runner = PreferenceLearningRunner(repo) { listOf(fake) }
            runner.run(plan.id, false, { false }) { _, _, _ -> }
            assertEquals("FAILED", repo.dao.run(plan.id)?.status)
            assertEquals(1, repo.dao.nodes(plan.id).count { it.status == "SUCCEEDED" })
            val successful = repo.dao.nodes(plan.id).single { it.status == "SUCCEEDED" }
            fake.failAt = -1
            runner.run(plan.id, false, { false }) { _, _, _ -> }
            assertEquals("READY_FOR_REVIEW", repo.dao.run(plan.id)?.status)
            assertEquals(105, repo.dao.run(plan.id)?.processedCaseCount)
            assertEquals(successful, repo.dao.nodes(plan.id).single { it.nodeId == successful.nodeId })
            assertNull(repo.dao.active())
            val draft = repo.dao.usableProfiles().single()
            assertFalse(repo.activate(draft.version))
            val coverage = repo.review(draft.version)?.coverage?.get("tag:901")
            assertEquals(105, coverage?.positiveIds?.size)
            repo.editRule(draft.version, "tag:901", PreferenceRuleOverride(reviewed = true))
            assertTrue(repo.activate(draft.version))
            assertEquals(draft.version, repo.dao.active()?.version)
            assertEquals(1, repo.overview().pending)

            val copiedDraft = repo.copyAsDraft(draft.version)
            assertEquals(draft.version, repo.dao.active()?.version)
            assertEquals(draft.runId, repo.dao.profile(copiedDraft)?.runId)

            db.withTransaction {
                db.aiReferenceDao().setExcluded(listOf("video-1"), true, 1000)
                PreferenceSourceInvalidation(db).casesChanged(setOf("video-1"))
            }
            db.aiReferenceDao().setExcluded(listOf("video-1"), false, 1001)
            assertFalse(repo.activate(draft.version))
            assertEquals("INVALID", repo.dao.profile(draft.version)?.status)
            assertFalse(repo.activate(copiedDraft))
            assertEquals("INVALID", repo.dao.profile(copiedDraft)?.status)
        } finally { db.close() }
    }
}
