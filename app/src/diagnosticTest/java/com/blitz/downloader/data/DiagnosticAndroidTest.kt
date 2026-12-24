package com.blitz.downloader.data

import android.app.Application
import android.content.ContentValues
import android.content.ContextWrapper
import com.blitz.downloader.config.AppSettings
import com.blitz.downloader.data.db.AppDatabase
import com.blitz.downloader.llm.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode
import java.io.File

/** 只用临时应用目录、合成记录和模拟系统，不读取已安装应用。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, manifest = Config.NONE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
class DiagnosticAndroidTest {
    private val context get() = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getPackageName() = "com.blitz.downloader.recoveryvalidation"
    }

    @Config(application = DiagnosticLearningApp::class)
    @Test fun thresholdFrameIsBoundToTagVideoAndFileRevision() {
        val c = context
        val source = File.createTempFile("threshold", ".mp4", c.cacheDir)
        fun choice(tag: Long = 1, video: String = "example") = ThresholdFrameChoice(c, tag, video, source)
        val original = choice()
        assertNull(original.time)
        original.select(0L)
        assertEquals(0L, choice().time)
        assertNotEquals(original.cacheKey(0), original.cacheKey(null))
        assertNull(choice(tag = 2).time)
        assertNull(choice(video = "other").time)
        original.select(null)
        assertNull(choice().time)
        original.select(1500L)
        source.writeText("new file")
        assertNull(choice().time)
        assertNotEquals(original.cacheKey(null), choice().cacheKey(null))
    }

    @Test fun rotateConnectionInvalidatesPreviousEpochAndRedactsSecrets() {
        val c = context
        val prefs = AppSettings.diagnostics(c)
        fun epoch() = prefs.getString("epoch","initial")
        val initial = epoch()
        AppSettings.setOpenAiConfig(c,"fixture-key-first","test-model")
        val first = epoch()
        assertNotEquals(initial,first)
        assertFalse(DiagnosticStorage.safe(c,"fixture-key-first").contains("fixture-key-first"))
        AppSettings.setOpenAiConfig(c,"fixture-key-second","test-model")
        val rotated = epoch()
        assertNotEquals(first,rotated)
        AppSettings.setAiSuggestionEnabled(c,false)
        assertNotEquals(rotated,epoch())
        assertFalse(prefs.getBoolean("agent",false))
    }

    @Test fun openAndReopenRoom41() {
        val c = context
        val name = "diagnostic-${newUuid()}.db"
        val schema = File("schemas/com.blitz.downloader.data.db.AppDatabase/41.json")
        val tables = JSONObject(schema.readText()).getJSONObject("database").getJSONArray("entities")
        val original = mutableMapOf<String, ContentValues>()
        c.openOrCreateDatabase(name,0,null).use { db ->
            for (i in 0 until tables.length()) {
                val table = tables.getJSONObject(i)
                val t = table.getString("tableName")
                fun create(o: JSONObject) = db.execSQL(o.getString("createSql").replace("\${TABLE_NAME}",t))
                create(table)
                val indices = table.getJSONArray("indices")
                for (j in 0 until indices.length()) create(indices.getJSONObject(j))
                val values = ContentValues()
                db.rawQuery("PRAGMA table_info(`$t`)",null).use { fields ->
                    while (fields.moveToNext()) {
                        val key = fields.getString(1)
                        when (fields.getString(2)) {
                            "INTEGER" -> values.put(key,1L)
                            "REAL" -> values.put(key,0.5)
                            else -> values.put(key,"sample")
                        }
                    }
                }
                db.insertOrThrow(t,null,values)
                original[t] = values
            }
            db.version = 41
        }
        repeat(2) {
            val room = AppDatabase.open(c,name)
            try {
                val sql = room.openHelper.writableDatabase
                assertEquals(46,sql.version)
                sql.query("SELECT COUNT(*) FROM threshold_video_check").use { rows ->
                    assertTrue(rows.moveToFirst())
                    assertEquals(0,rows.getInt(0))
                }
                for ((table,row) in original) sql.query("SELECT * FROM `$table`").use { cursor ->
                    assertTrue(table,cursor.moveToFirst())
                    row.keySet().forEach { col ->
                        assertEquals("$table.$col",row.getAsString(col),cursor.getString(cursor.getColumnIndexOrThrow(col)))
                    }
                    assertFalse(cursor.moveToNext())
                }
                sql.query("SELECT analysisUuid FROM video_ai_analysis").use {
                    assertTrue(it.moveToFirst())
                    assertTrue(it.isNull(0))
                }
                sql.query("SELECT * FROM diagnostic_correction").use { assertFalse(it.moveToFirst()) }
                sql.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
            } finally { room.close() }
        }
    }

    @Test fun storedHistorySourcesDoNotIncludeCurrentOrThresholdOnlyVideos() {
        val c = context
        AppSettings.diagnostics(c).edit().putBoolean("notice",true).commit()
        val bytes = File("../tools/diagnostics/sample").walk().first { it.extension=="jpg" }.readBytes()
        val tag = TagWordEntry(1,"蓝")
        val pair = TagThresholdSuggestion(1,"蓝",2,"上","下",
            ImagePart(bytes,false,source = "upper"),ImagePart(bytes,false,source = "lower"))
        val request = TagSuggestionRequest(ImagePart(bytes,false),emptyList(),"合成视频",listOf(tag),
            thresholds = listOf(pair), preferenceTextExamples = listOf(
                MultimodalEvidenceSample("文字",listOf("蓝"),sourceId = "upper")),
            multimodalEvidenceSamples = listOf(MultimodalEvidenceSample("历史",listOf("蓝"),sourceId = "prior")))
        fun save(value: TagSuggestionRequest): Snapshot {
            val id = newUuid()
            DiagnosticStorage.capture(c,id,"current","openai","mock",value,null,
                listOf(WirePart("合成输入"),WirePart(bytes=bytes),WirePart(bytes=bytes),WirePart(bytes=bytes)),
                "{}",TagSuggestionResponse(VisualFeatureProfile(),emptyList()),emptyList(),emptyList(),listOf("mock"))
            return DiagnosticStorage.archive(c).open(id,"current").snapshot
        }
        val excluded = listOf("upper","lower","prior","current")
        val mixed = save(request)
        assertEquals(listOf("upper","lower","prior"),mixed.sources)
        assertEquals(listOf("upper","prior"),mixed.historySources)
        assertEquals(listOf("upper","prior"),mixed.excludedWorks(excluded).map { it.id })
        val noHistory = save(request.copy(preferenceTextExamples = emptyList(),multimodalEvidenceSamples = emptyList()))
        assertEquals(emptyList<String>(),noHistory.historySources)
        assertTrue(noHistory.excludedWorks(excluded).isEmpty())
    }

    @Test fun isolatedCapturesAndDiskOnlyRetry() {
        val c = context
        val prefs = AppSettings.diagnostics(c)
        assertFalse(prefs.getBoolean("agent",false))
        assertTrue(AppSettings.focus(c).isEmpty())
        val bytes = File("../tools/diagnostics/sample").walk().first { it.extension=="jpg" }.readBytes()
        val request = TagSuggestionRequest(ImagePart(bytes,false),emptyList(),"合成视频",
            listOf(TagWordEntry(1,"蓝"),TagWordEntry(2,"颜色"),TagWordEntry(3,"黄")))
        fun capture(id: String, raw: List<TagCandidate>, final: List<TagCandidate>) =
            DiagnosticStorage.capture(c,id,"same","openai","mock",request,null,
                listOf(WirePart("原始输入"),WirePart(bytes=bytes)),"{}",TagSuggestionResponse(VisualFeatureProfile(),raw),
                final,emptyList(),listOf("mock"))
        val first = newUuid()
        val second = newUuid()
        assertTrue(runCatching { capture(first,emptyList(),emptyList()) }.exceptionOrNull() is IllegalStateException)
        assertFalse(DiagnosticStorage.root(c).resolve(first).exists())
        prefs.edit().putBoolean("notice",true).commit()
        val blue = TagCandidate(1,0.8f,tagName="蓝")
        capture(second,listOf(blue.copy(tagId=99),TagCandidate(3,0.5f)),listOf(blue,TagCandidate(2,0.8f)))
        assertTrue(runCatching { DiagnosticStorage.retry(c,first,"other") }.isFailure)
        DiagnosticStorage.retry(c,first,"same")
        val saved = DiagnosticStorage.archive(c)
        val empty = saved.open(first,"same").snapshot
        assertTrue(empty.raw.isEmpty() && empty.result.isEmpty())
        assertArrayEquals(bytes,saved.image(first,empty.pictures.single()))
        val repaired = saved.open(second,"same").snapshot
        assertEquals(setOf("99","3"),repaired.raw.keys)
        assertEquals(setOf("1","2"),repaired.result.keys)
        assertTrue(repaired.processing.any { it.contains("99 → 1") })
        assertTrue(repaired.localCheck("3").contains("移除"))
        assertTrue(repaired.localCheck("2").contains("补齐"))
        assertTrue(repaired.localCheck("4").contains("未进入"))
        assertTrue(empty.localCheck("1").contains("未知"))
        assertTrue(runCatching { DiagnosticStorage.retry(c,first,"same") }.isFailure)
        val original = repaired.pictures.single()
        val extraBytes = bytes + byteArrayOf(2)
        val extra = DiagnosticStorage.picture("原视频补图 · 首次未发送 · 600ms",extraBytes,"high",600)
        val correction = DiagnosticEvent(second,"corrections",order=1,state="确认",targets=listOf("3"),
            question="补充证据",pictures=listOf(original,extra),learn=true)
        saved.publish(repaired,correction,mapOf(extra.path to extraBytes))
        val reopened = DiagnosticStorage.archive(c).open(second,"same")
        assertEquals(repaired,reopened.snapshot)
        assertTrue(reopened.protected)
        assertEquals(600L,reopened.events.single().pictures.last().estimatedMs)
        assertTrue(DiagnosticPrompts.review(reopened.snapshot,listOf("3")) { saved.image(second,it) }
            .none { it.bytes?.contentEquals(extraBytes)==true || it.text.orEmpty().contains("补充证据") })
        check(DiagnosticStorage.root(c).canonicalFile.parentFile == c.cacheDir.canonicalFile)
        assertTrue(DiagnosticStorage.root(c).resolve(second).resolve(extra.path).delete())
        val missing = saved.open(second,"same")
        assertFalse(missing.usable)
        assertTrue(missing.issues.any { it.contains("缺失") })
        assertTrue(saved.open(first,"same").usable)
    }
}
