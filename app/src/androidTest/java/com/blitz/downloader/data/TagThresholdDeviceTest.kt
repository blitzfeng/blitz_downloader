package com.blitz.downloader.data

import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.blitz.downloader.config.AiService
import com.blitz.downloader.config.AppSettings
import com.blitz.downloader.data.db.AppDatabase
import com.blitz.downloader.data.db.DownloadedVideoEntity
import com.blitz.downloader.data.db.TagThresholdExamples
import com.blitz.downloader.data.db.VideoAiAnalysisEntity
import com.blitz.downloader.llm.providers.OpenAiProvider
import com.blitz.downloader.llm.providers.OpenAiResponsesApi
import com.blitz.downloader.model.ThresholdVerdict
import com.blitz.downloader.model.filter.TagQuery
import com.blitz.downloader.model.filter.TagQueryRule
import com.blitz.downloader.model.filter.TagQueryOp
import com.blitz.downloader.model.ThresholdReference
import com.blitz.downloader.model.ThresholdSupplements
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import retrofit2.Response

@RunWith(AndroidJUnit4::class)
class TagThresholdDeviceTest {
    @Test fun samplePagesSearchAllRowsAndKeepScope() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val file = File.createTempFile("picker", ".mp4", context.cacheDir)
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val tags = VideoTagRepository(context, db)
            val repository = TagThresholdRepository(context, db, tags)
            listOf("父", "子", "孙", "夯", "B", "C").forEach { tags.createTag(it) }
            tags.setParentTag("子", "父")
            tags.setParentTag("孙", "子")
            for (n in 1..65) {
                val id = "sample$n"
                db.downloadedVideoDao().insert(DownloadedVideoEntity(
                    awemeId = id, downloadType = "post", userName = "样片", createdAtMillis = 1L,
                    desc = if (n == 1) "Search_100%" else "", filePath = if (n == 64) "" else file.path,
                ))
                if (n != 5) tags.addTag(id, "父")
                if (n == 2) tags.addTag(id, "子")
                if (n == 3) tags.addTag(id, "孙")
                if (n in 1..3) tags.addTag(id, "B")
                if (n in 4..5) tags.addTag(id, "C")
                if (n == 4) tags.addTag(id, "夯")
            }
            val base = SampleFilter(ordinaryTag = "父", reserved = setOf("sample63", "sample62"))
            val first = repository.samplePage(base)
            val second = repository.samplePage(base, checkNotNull(first.next))
            val last = repository.samplePage(base, checkNotNull(second.next))
            assertEquals(listOf(30, 30, 1), listOf(first, second, last).map { it.items.size })
            assertNull(last.next)
            assertEquals((65 downTo 1).filterNot { it in setOf(64,63,62,5) }.map { "sample$it" },
                (first.items + second.items + last.items).map { it.id })
            suspend fun ids(filter: SampleFilter) = repository.samplePage(filter).items.map { it.id }
            assertEquals(listOf("sample1"), ids(base.copy(keyword = "search_100%")))
            assertTrue(ids(base.copy(keyword = "%' OR 1=1 --")).isEmpty())
            val rules = TagQuery("父", listOf(TagQueryRule(TagQueryOp.AND, "B"),
                TagQueryRule(TagQueryOp.OR, "C"), TagQueryRule(TagQueryOp.NOT, "子")))
            val combined = base.copy(rules = SampleRules(rules))
            assertEquals(listOf("sample4", "sample3", "sample1"), ids(combined))
            assertEquals(listOf("sample1"), ids(combined.copy(needsModifier = false, rules = SampleRules(rules, true))))
            assertEquals(listOf("sample4"), ids(base.copy(sameTags = listOf("父","C"))))
            assertEquals(listOf("sample4"), ids(base.copy(keyword = "夯", needsModifier = true)))
        } finally {
            db.close()
            file.delete()
        }
        Unit
    }

    @Test
    fun ordinaryAnalysisLoadsAllUsablePairsAndLimitsSupplementalImages() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val cache = kotlin.io.path.createTempDirectory(context.cacheDir.toPath(), "threshold-pairs-").toFile()
        val source = File(cache, "samples.mp4")
        instrumentation.context.assets.open("recovery-pattern.mp4").use { input ->
            source.outputStream().use { input.copyTo(it) }
        }
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val tags = VideoTagRepository(context, db)
            val styles = listOf("纯欲", "甜妹", "美腿", "优雅")
            (styles + listOf("穿搭", "夯")).forEach { tags.createTag(it) }
            val vocabulary = tags.getAvailableTagEntities()
            val ids = vocabulary.associate { it.tagName to it.id }
            val repository = TagThresholdRepository(context, db, tags)
            val loader = TagThresholdSuggestionLoader(context, db, cache)
            suspend fun saveSamples(name: String) {
                for (suffix in listOf("上", "下", "补上", "补下")) {
                    val id = "$name$suffix"
                    db.downloadedVideoDao().insert(DownloadedVideoEntity(
                        awemeId = id, downloadType = "post", userName = "测试", filePath = source.absolutePath,
                    ))
                    tags.addTag(id, name)
                    if (suffix.endsWith("上")) tags.addTag(id, "夯")
                }
                repository.saveExamples(TagThresholdExamples(ids.getValue(name), "${name}上", "${name}上理由", "${name}下", "${name}下理由"),
                    supplements = ThresholdSupplements(
                        listOf(ThresholdReference("${name}补上", "补充达标")), listOf(ThresholdReference("${name}补下", "补充略低")),
                    ))
            }
            saveSamples("甜妹")
            val original = loader.load("待评", vocabulary, null).single()
            assertEquals("甜妹", original.ordinaryTagName)
            val choice = ThresholdFrameChoice(context, ids.getValue("甜妹"), "甜妹上", source)
            try {
                choice.select(100)
                val pinned = loader.load("待评", vocabulary, null).single()
                assertEquals(100L, pinned.upperFrame.estimatedMs)
                assertEquals(original.lowerFrame.estimatedMs, pinned.lowerFrame.estimatedMs)
                assertEquals(100L, loader.load("待评", vocabulary, null).single().upperFrame.estimatedMs)
            } finally {
                choice.select(null)
            }
            assertEquals(original.upperFrame.estimatedMs, loader.load("待评", vocabulary, null).single().upperFrame.estimatedMs)
            saveSamples("纯欲")
            val thresholdDao = db.tagThresholdDao()
            val hashes = listOf("纯欲", "甜妹").associate { name ->
                val id = ids.getValue(name)
                id to thresholdReferenceHash(checkNotNull(thresholdDao.examples(id)), thresholdDao.references(id))
            }
            val rules = listOf("纯欲", "甜妹").associate { name -> listOf(ids.getValue(name), ids.getValue("夯")).sorted() to "${name}组合规则" }
            val preference = PreferenceContext(1, "", emptyList(), emptyList(), emptyList(), rules, hashes)
            val stale = loader.load("待评", vocabulary, preference.copy(thresholdReferenceHashes = emptyMap()))
            assertTrue(stale.all { it.preferenceRule == null })
            assertEquals(4, original.supplements.size + 2)
            val both = loader.load("待评", vocabulary, preference)
            assertEquals(listOf("纯欲上理由", "甜妹上理由"), both.map { it.upperReason })
            assertEquals(listOf("纯欲组合规则", "甜妹组合规则"), both.map { it.preferenceRule })
            assertEquals(listOf(1, 1), both.map { it.supplements.size })
            assertEquals("甜妹", loader.load("纯欲上", vocabulary, preference).single().ordinaryTagName)

            saveSamples("美腿")
            saveSamples("优雅")
            tags.renameTag("美腿", "长腿")
            val expandedVocabulary = tags.getAvailableTagEntities()
            val legsId = ids.getValue("美腿")
            val legsHash = thresholdReferenceHash(checkNotNull(thresholdDao.examples(legsId)), thresholdDao.references(legsId))
            val expandedPreference = preference.copy(
                thresholdRules = rules + (listOf(legsId, ids.getValue("夯")).sorted() to "长腿组合规则"),
                thresholdReferenceHashes = hashes + (legsId to legsHash),
            )
            val all = loader.load("待评", expandedVocabulary, expandedPreference)
            assertEquals(setOf("纯欲", "甜妹", "长腿", "优雅"), all.map { it.ordinaryTagName }.toSet())
            assertEquals(8, all.sumOf { 2 + it.supplements.size })
            val legs = all.single { it.ordinaryTagName == "长腿" }
            assertEquals(legsId, legs.ordinaryTagId)
            assertEquals("美腿上理由", legs.upperReason)
            assertEquals("长腿组合规则", legs.preferenceRule)

            tags.removeTag("甜妹下", "甜妹")
            val restricted = expandedVocabulary.map { tag ->
                when (tag.tagName) {
                    "长腿" -> tag.copy(enableAi = false)
                    "优雅" -> tag.copy(categoryOnly = true)
                    else -> tag
                }
            }
            assertEquals("纯欲", loader.load("待评", restricted, expandedPreference).single().ordinaryTagName)
            assertTrue(loader.load("待评", expandedVocabulary.filterNot { it.tagName == "夯" }, expandedPreference).isEmpty())
        } finally {
            db.close()
            cache.deleteRecursively()
        }
    }

    @Test
    fun migratesV38AndResumesOnlyFailedComparisonBeforeConfirmingSelectedVideos() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val databaseName = "tag-threshold-${UUID.randomUUID()}.db"
        val schema = instrumentation.context.assets.open("com.blitz.downloader.data.db.AppDatabase/38.json")
            .bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
        val legacy = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(databaseName)
                .callback(object : SupportSQLiteOpenHelper.Callback(38) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        val tables = schema.getJSONArray("entities")
                        for (index in 0 until tables.length()) {
                            val table = tables.getJSONObject(index)
                            val name = table.getString("tableName")
                            db.execSQL(table.getString("createSql").replace("\${TABLE_NAME}", name))
                            val indices = table.getJSONArray("indices")
                            for (i in 0 until indices.length()) {
                                db.execSQL(indices.getJSONObject(i).getString("createSql").replace("\${TABLE_NAME}", name))
                            }
                        }
                        db.execSQL("INSERT INTO tags VALUES ('纯欲',0,'',7,'标签定义','',1,0,0)")
                        db.execSQL("INSERT INTO tags VALUES ('夯',1,'',8,'','',1,0,0)")
                        db.execSQL("INSERT INTO tags VALUES ('风格',2,'',9,'','',1,0,1)")
                        db.execSQL("INSERT INTO video_tags VALUES ('legacy','纯欲')")
                        db.execSQL("INSERT INTO tag_threshold_examples VALUES (7,'upper','刚达标理由','lower','略低理由')")
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build(),
        )
        legacy.writableDatabase
        legacy.close()
        val db = Room.databaseBuilder(context, AppDatabase::class.java, databaseName).build()
        val tags = VideoTagRepository(context, db)
        val existingConfig = AppSettings.getAiConnections(context).firstOrNull { it.service == AiService.OPENAI }
        val existingRules = AppSettings.getCommonThresholdRules(context)
        val source = File.createTempFile("threshold-fixture-", ".mp4", context.cacheDir)
        var persistedFrames: File? = null
        try {
            assertEquals(listOf("纯欲"), tags.getTagsForVideo("legacy"))
            assertEquals("刚达标理由", db.tagThresholdDao().examples(7)?.upperReason)
            AppSettings.setOpenAiConfig(context, "fixture-key", "gpt-6.1-terra")
            val api = TestComparisonApi()
            fun repository() = TagThresholdRepository(context, db, tags) { OpenAiProvider(it, api, api) }
            val first = repository()
            assertEquals(listOf("纯欲"), first.ordinaryTags().map { it.tagName })
            val candidates = listOf("a", "b", "c", "d")
            for (id in candidates + listOf("upper", "lower", "already", "excellent", "new-upper",
                "upper-style-1", "upper-style-2", "lower-style-1", "lower-style-2", "other-tag")) {
                db.downloadedVideoDao().insert(DownloadedVideoEntity(
                    awemeId = id, downloadType = "post", userName = "样例", filePath = source.absolutePath,
                ))
                if (id != "other-tag") tags.addTag(id, "纯欲")
            }
            for (id in listOf("upper", "already", "new-upper", "upper-style-1", "upper-style-2", "other-tag")) {
                tags.addTag(id, "夯")
            }
            val choices = first.samplePage(SampleFilter(ordinaryTag = "纯欲")).items
            assertEquals(setOf("upper", "already", "new-upper", "upper-style-1", "upper-style-2"),
                choices.filter { it.hasModifier }.map { it.id }.toSet())
            assertEquals(candidates.toSet() + setOf("lower", "excellent", "lower-style-1", "lower-style-2"),
                choices.filterNot { it.hasModifier }.map { it.id }.toSet())
            val supplements = ThresholdSupplements(
                listOf(ThresholdReference("upper-style-1", "自然表现达标"), ThresholdReference("upper-style-2", "反差表现达标")),
                listOf(ThresholdReference("lower-style-1", "表现短暂"), ThresholdReference("lower-style-2", "表现较弱")),
            )
            assertTrue(first.excellent(7).isEmpty())
            first.saveExamples(TagThresholdExamples(7, "upper", "刚达标理由", "lower", "略低理由"),
                listOf(ThresholdReference("excellent", "反差稳定")), supplements)
            assertEquals(supplements, first.supplements(7))
            val invalid = runCatching { first.saveExamples(TagThresholdExamples(7, "a", "理由", "lower", "略低理由")) }.exceptionOrNull()
            assertTrue(invalid is IllegalArgumentException)
            assertEquals("upper", first.examples(7)?.upperVideoId)
            assertEquals(listOf("纯欲"), tags.getTagsForVideo("excellent"))
            val learner = AiPreferenceRepository(context, db)
            val tagList = db.tagDao().getAllEntities()
            val excellent = checkNotNull(learner.cases.get("excellent", tagList)).thresholdDecisions!!.single()
            assertTrue(excellent.positive)
            assertEquals("反差稳定", excellent.reason)
            assertFalse(checkNotNull(learner.cases.get("lower", tagList)).thresholdDecisions!!.single().positive)
            assertTrue(checkNotNull(learner.cases.get("upper-style-1", tagList)).thresholdDecisions!!.single().positive)
            assertFalse(checkNotNull(learner.cases.get("lower-style-2", tagList)).thresholdDecisions!!.single().positive)
            val selected = candidates + listOf("upper", "already", "missing", "lower-style-1", "upper-style-2")
            val prep = first.prepare(7, selected)
            assertEquals(candidates, prep.eligible)
            assertEquals(3, prep.references)
            assertEquals(1, prep.alreadyMarked)
            assertEquals(1, prep.missing)

            AppSettings.setCommonThresholdRules(context, "对照清晰可见的画面")
            val id = first.create(7, selected)
            AppSettings.setCommonThresholdRules(context, "关键表现须持续出现")
            val frameDirectory = File(context.filesDir, "tag-threshold-frames/$id")
            persistedFrames = frameDirectory
            check(frameDirectory.mkdirs())
            for (code in listOf("01", "02", "03", "04", "upper", "lower") + supplements.byCode().keys) {
                File(frameDirectory, "$code-1.jpg").writeBytes(byteArrayOf(1, 2, 3))
                File(frameDirectory, "$code-2.jpg").writeBytes(byteArrayOf(3, 2, 1))
                File(frameDirectory, "$code.count").writeText("2")
            }
            first.run(id)
            val partial = first.readReview(id)!!
            assertEquals(3, partial.succeeded)
            assertFalse(partial.complete)
            assertTrue(partial.steps.getValue("Q2").error!!.contains("408"))
            assertEquals(listOf("纯欲"), tags.getTagsForVideo("b"))

            first.saveExamples(TagThresholdExamples(7, "new-upper", "更新后的刚达标", "lower", "更新后的略低"),
                supplements = ThresholdSupplements())
            val newComparison = first.readReview(first.create(7, selected))!!
            assertEquals("new-upper", newComparison.input.upper.videoId)
            assertEquals("更新后的刚达标", newComparison.input.upper.reason)
            assertNull(newComparison.input.supplements)
            assertEquals("关键表现须持续出现", newComparison.input.commonThresholdRules)
            val resumed = repository()
            resumed.run(id)
            val complete = resumed.readReview(id)!!
            assertTrue(complete.complete)
            assertEquals("刚达标理由", complete.input.upper.reason)
            assertEquals("略低理由", complete.input.lower.reason)
            assertEquals(supplements, complete.input.supplements)
            assertEquals("对照清晰可见的画面", complete.input.commonThresholdRules)
            assertEquals(listOf(listOf("01", "02"), listOf("03", "04"), listOf("02", "03"), listOf("04", "01"),
                listOf("03", "04")), api.callCodes)
            assertEquals("02", complete.candidates.first().code)
            assertTrue(complete.candidates.first().differs)
            assertEquals(ThresholdVerdict.REACHES, complete.candidates.first().initial?.verdict)
            assertEquals(ThresholdVerdict.BELOW, complete.candidates.first().recheck?.verdict)
            assertTrue(complete.selected.isEmpty())
            assertEquals(listOf("纯欲"), tags.getTagsForVideo("b"))

            resumed.setSelected(id, "b", true)
            resumed.setSelected(id, "c", true)
            resumed.setBelow(id, "d", true)
            tags.renameTag("纯欲", "纯欲改名")
            tags.removeTag("c", "纯欲改名")
            assertEquals(ThresholdApproval(1, 1), resumed.confirm(id))
            assertEquals(setOf("纯欲改名", "夯"), tags.getTagsForVideo("b").toSet())
            assertEquals(listOf("纯欲改名"), tags.getTagsForVideo("a"))
            assertTrue(tags.getTagsForVideo("c").isEmpty())
            assertTrue(db.tagThresholdDao().learningExamples("a").isEmpty())
            assertTrue(db.tagThresholdDao().learningExamples("b").single().positive)
            assertFalse(db.tagThresholdDao().learningExamples("d").single().positive)
            assertEquals(1, db.downloadedVideoDao().getByAwemeId("b")?.tagEditCount)
            resumed.confirm(id)
            assertEquals(1, db.downloadedVideoDao().getByAwemeId("b")?.tagEditCount)

            tags.createTag("甜妹")
            tags.createTag("美腿")
            val analysisId = db.videoAiAnalysisDao().insert(VideoAiAnalysisEntity(
                awemeId = "a", provider = "fake", model = "fixture", profileVersion = 1,
                succeeded = true, createdAtMillis = 1L, examinedThresholdTagId = 7,
            ))
            tags.setTagsAsUserEdit("a", listOf("纯欲改名"), analysisId = analysisId)
            assertTrue(db.tagThresholdDao().learningExamples("a").isEmpty())
            tags.setTagsAsUserEdit("a", listOf("甜妹", "夯"), analysisId = analysisId, thresholdPositiveTag = "纯欲改名")
            assertEquals(setOf("甜妹", "夯"), tags.getTagsForVideo("a").toSet())
            assertTrue(db.tagThresholdDao().learningExamples("a").isEmpty())
            tags.setTagsAsUserEdit("a", listOf("纯欲改名", "美腿", "夯"), analysisId = analysisId)
            assertEquals(setOf("纯欲改名", "美腿", "夯"), tags.getTagsForVideo("a").toSet())
            assertTrue(db.tagThresholdDao().learningExamples("a").isEmpty())
            assertTrue(learner.cases.get("a", db.tagDao().getAllEntities())!!.decisions.none { it.tagId == 8L })
            tags.setTagsAsUserEdit("a", listOf("纯欲改名"), analysisId = analysisId, thresholdBelowTags = listOf("纯欲改名"))
            assertFalse(db.tagThresholdDao().learningExamples("a").single().positive)
            tags.setTagsAsUserEdit("a", listOf("纯欲改名", "夯"), analysisId = analysisId)
            assertFalse(db.tagThresholdDao().learningExamples("a").single().positive)
            tags.setTagsAsUserEdit("a", listOf("纯欲改名", "甜妹", "夯"), analysisId = analysisId,
                thresholdPositiveTag = "纯欲改名")
            assertEquals(7L, db.tagThresholdDao().learningExamples("a").single().tagId)
            assertTrue(db.tagThresholdDao().learningExamples("a").single().positive)

            val sweetId = db.tagDao().getAllEntities().single { it.tagName == "甜妹" }.id
            val dualAnalysisId = db.videoAiAnalysisDao().insert(VideoAiAnalysisEntity(
                awemeId = "a", provider = "fake", model = "fixture", profileVersion = 1,
                succeeded = true, createdAtMillis = 2L, examinedThresholdTagIds = "7,$sweetId",
            ))
            tags.setTagsAsUserEdit("a", listOf("纯欲改名", "甜妹", "美腿"), analysisId = dualAnalysisId,
                thresholdBelowTags = listOf("甜妹", "美腿"))
            assertEquals(mapOf(7L to true, sweetId to false),
                db.tagThresholdDao().learningExamples("a").associate { it.tagId to it.positive })
            tags.setTagsAsUserEdit("a", listOf("纯欲改名", "甜妹", "夯"), analysisId = dualAnalysisId,
                thresholdPositiveTag = "甜妹")
            assertEquals(mapOf(7L to true, sweetId to true),
                db.tagThresholdDao().learningExamples("a").associate { it.tagId to it.positive })
        } finally {
            AppSettings.setOpenAiConfig(context, existingConfig?.apiKey.orEmpty(), existingConfig?.model.orEmpty())
            AppSettings.setCommonThresholdRules(context, existingRules.orEmpty())
            db.close()
            context.deleteDatabase(databaseName)
            source.delete()
            persistedFrames?.deleteRecursively()
        }
        Unit
    }

    private class TestComparisonApi : OpenAiResponsesApi {
        val callCodes = mutableListOf<List<String>>()

        override suspend fun create(
            authorization: String,
            body: Map<String, Any>,
            trace: com.blitz.downloader.llm.LlmNetworkTrace?,
        ): Response<okhttp3.ResponseBody> {
            val input = body["input"] as List<*>
            val content = (input.single() as Map<*, *>)["content"] as List<*>
            val text = content.mapNotNull { (it as Map<*, *>)["text"] as? String }
            assertTrue(text.first().contains("刚达标理由") && text.first().contains("略低理由"))
            assertTrue(text.first().contains("自然表现达标") && text.first().contains("表现较弱"))
            assertTrue(text.first().contains("对照清晰可见的画面"))
            assertFalse(text.first().contains("关键表现须持续出现"))
            assertEquals(8, content.count { (it as Map<*, *>)["type"] == "input_image" })
            assertEquals(4, text.drop(1).count { it.contains("补充") })
            assertEquals("gpt-6.1-terra", body["model"])
            assertEquals(false, body["store"])
            val codes = text.drop(1).filter { it.startsWith("候选 ") }.map { it.substringAfter("候选 ").substringBefore(" ·") }
            callCodes.add(codes)
            val type = "application/json".toMediaType()
            if (callCodes.size == 2) return Response.error(408, "{}".toResponseBody(type))
            val items = JSONArray()
            for (code in codes) {
                val below = code == "04" || (code == "02" && "03" in codes)
                items.put(JSONObject().put("code", code).put("status", if (below) "below_threshold" else "reaches_threshold")
                    .put("reason", "模拟画面理由").put("frames", JSONArray().put(1))
                    .put("upperFrames", JSONArray().put(1)).put("lowerFrames", JSONArray().put(1)))
            }
            val message = JSONObject().put("type", "message").put("content", JSONArray().put(
                JSONObject().put("type", "output_text").put("text", JSONObject().put("items", items).toString()),
            ))
            return Response.success(JSONObject().put("status", "completed").put("output", JSONArray().put(message))
                .toString().toResponseBody(type))
        }
    }
}
