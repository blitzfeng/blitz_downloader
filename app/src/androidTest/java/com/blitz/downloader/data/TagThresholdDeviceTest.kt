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
            val choices = first.choices("纯欲")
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

            val id = first.create(7, selected)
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
            val resumed = repository()
            resumed.run(id)
            val complete = resumed.readReview(id)!!
            assertTrue(complete.complete)
            assertEquals("刚达标理由", complete.input.upper.reason)
            assertEquals("略低理由", complete.input.lower.reason)
            assertEquals(supplements, complete.input.supplements)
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
            tags.setTagsAsUserEdit("a", listOf("纯欲改名"), analysisId = analysisId, thresholdBelow = true)
            assertFalse(db.tagThresholdDao().learningExamples("a").single().positive)
            tags.setTagsAsUserEdit("a", listOf("纯欲改名", "夯"), analysisId = analysisId)
            assertFalse(db.tagThresholdDao().learningExamples("a").single().positive)
            tags.setTagsAsUserEdit("a", listOf("纯欲改名", "甜妹", "夯"), analysisId = analysisId,
                thresholdPositiveTag = "纯欲改名")
            assertEquals(7L, db.tagThresholdDao().learningExamples("a").single().tagId)
            assertTrue(db.tagThresholdDao().learningExamples("a").single().positive)
        } finally {
            AppSettings.setOpenAiConfig(context, existingConfig?.apiKey.orEmpty(), existingConfig?.model.orEmpty())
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
