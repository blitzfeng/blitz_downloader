package com.blitz.downloader.data

import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.blitz.downloader.data.db.AppDatabase
import com.blitz.downloader.data.db.DownloadedVideoEntity
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CategoryOnlyTagMigrationTest {
    @Test
    fun upgradeAndEnableOnlyCleansTheConfirmedParent() = runBlocking {
        val instrument = InstrumentationRegistry.getInstrumentation()
        val context = instrument.targetContext
        val name = "category-migration-${UUID.randomUUID()}.db"
        val schema = instrument.context.assets.open("com.blitz.downloader.data.db.AppDatabase/36.json")
            .bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(36) {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        val entities = schema.getJSONArray("entities")
                        for (i in 0 until entities.length()) {
                            val entity = entities.getJSONObject(i)
                            val table = entity.getString("tableName")
                            db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                            val indices = entity.getJSONArray("indices")
                            for (j in 0 until indices.length()) {
                                db.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                            }
                        }
                        db.execSQL("INSERT INTO tags VALUES ('风格', 0, '', 23, '综合判断', '风格收藏', 1, 1)")
                        db.execSQL("INSERT INTO tags VALUES ('性感', 1, '风格', 26, '', '', 1, 0)")
                        db.execSQL("INSERT INTO tags VALUES ('颜值', 2, '', 15, '', '', 1, 0)")
                        db.execSQL("INSERT INTO video_tags VALUES ('existing', '风格'), ('existing', '性感'), ('existing', '颜值')")
                    }

                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build(),
        )
        helper.writableDatabase
        helper.close()
        val db = Room.databaseBuilder(context, AppDatabase::class.java, name).build()
        try {
            val repo = VideoTagRepository(context, db)
            val tags = db.videoTagDao()
            assertTrue(db.tagDao().getAllEntities().all { it.aiFrequencyEnabled && !it.preferFrequentChildren })
            assertEquals(false, db.tagDao().isCategoryOnly("风格"))
            assertEquals(setOf("风格", "性感", "颜值"), tags.getTagsForVideo("existing").toSet())
            db.downloadedVideoDao().insert(DownloadedVideoEntity(
                awemeId = "existing", downloadType = "post", userName = "测试", tagEditCount = 3,
            ))

            assertEquals(1, repo.saveTagConfiguration("风格", "综合判断", true, true, true))
            assertEquals(false, db.tagDao().isCategoryOnly("风格"))
            assertNull(repo.saveTagConfiguration("风格", "综合判断", true, true, true, confirmedCount = 1))
            assertEquals(setOf("性感", "颜值"), tags.getTagsForVideo("existing").toSet())
            assertEquals(3, db.downloadedVideoDao().getByAwemeId("existing")!!.tagEditCount)
            assertFalse("风格" in repo.getAssignableTags())
            assertEquals("风格", repo.getParentMap()["性感"])
            assertNull(repo.getAssignableParentMap()["性感"])

            val automatic = async { repo.ensureCollectFolderTagLinked("existing", "风格收藏") }
            val manual = async { repo.addTagsAsUserEdit(listOf("existing"), listOf("风格")) }
            automatic.await()
            assertEquals(0, manual.await())
            repo.ensureCollectFolderTagLinked("existing", "风格")
            assertFalse(repo.setTagsAsUserEdit("existing", listOf("颜值", "风格", "性感")))
            assertEquals(setOf("性感", "颜值"), tags.getTagsForVideo("existing").toSet())

            assertNull(repo.saveTagConfiguration("风格", "综合判断", true, true, false))
            repo.addTag("existing", "风格")
            assertEquals(setOf("风格", "性感", "颜值"), tags.getTagsForVideo("existing").toSet())
        } finally {
            db.close()
            context.deleteDatabase(name)
        }
        Unit
    }
}
