package com.blitz.downloader.data

import android.content.ContextWrapper
import androidx.room.Room
import com.blitz.downloader.BlitzApp
import com.blitz.downloader.data.db.DatabaseSnapshot
import com.blitz.downloader.cloud.CloudRestore
import com.blitz.downloader.cloud.verifyCloudDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.blitz.downloader.data.db.AppDatabase
import kotlinx.coroutines.*
import com.blitz.downloader.data.db.ThresholdVideoCheck
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ThresholdVideoMigrationTest {
    @Test
    fun version42KeepsStateAndInterruptsInFlightOnly() = migrate(42)
    @Test fun preservesExplicitChoices43() = migrate(43)
    @Test fun preservesExplicitChoices44() = migrate(44)
    @Test fun preservesGeneralAndExplicitChoices45() = migrate(45)

    private fun migrate(version:Int) = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val name = "video-migration.db"
        context.deleteDatabase(name)
        val schema = JSONObject(instrumentation.context.assets.open(
            "com.blitz.downloader.data.db.AppDatabase/$version.json",
        ).bufferedReader().use { it.readText() }).getJSONObject("database")
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(version) {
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
                        val setup = schema.getJSONArray("setupQueries")
                        for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
                        if(version==45) {
                            db.execSQL("INSERT INTO composite_annotation VALUES ('legacy','original')")
                            db.execSQL("INSERT INTO threshold_attribution VALUES ('explicit',2,'{\"type\":\"single\",\"members\":[{\"id\":9,\"role\":\"\"}]}',null)")
                        }
                        if(version>=43) {
                            db.execSQL("INSERT INTO tags VALUES ('纯欲',1,'',9,'','',1,0,0,1,0)")
                            for (id in listOf("explicit","inferred","unmarked")) {
                                db.execSQL("""INSERT INTO downloaded_videos VALUES
                                    (null,?,'','','0','video','','',0,'','','','','','',0,0,0,0,0,0,0,0,0)""",arrayOf(id))
                                db.execSQL("INSERT INTO video_tags VALUES (?,'纯欲')",arrayOf(id))
                                if(id!="unmarked") db.execSQL("INSERT INTO video_tags VALUES (?,'夯')",arrayOf(id))
                                if(id!="inferred") db.execSQL("INSERT INTO tag_threshold_learning_example VALUES (9,?,'REVIEW',1,'')",arrayOf(id))
                            }
                        }
                        db.execSQL("INSERT INTO ai_reference_exclusion VALUES ('excluded-record', 123)")
                        db.execSQL("INSERT INTO ai_preference_rule_profile VALUES (1,null,'DRAFT','[]','{}','{}','{}',1,null)")
                        db.execSQL("INSERT INTO ai_preference_rule_profile VALUES (2,null,'ACTIVE','[]','{}','{}','{}',2,3)")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build())
        helper.writableDatabase
        helper.close()
        if(version>=43) {
            val legacy=context.getDatabasePath(name)
            val app=BlitzApp.instance
            val template=java.io.File.createTempFile("template",".db",context.cacheDir)
            try {
                val latest=DatabaseSnapshot.create(app.database,template)
                val restore=CloudRestore(app)
                assertTrue(restore.compatibleSnapshot(template,latest,legacy,legacy.verifyCloudDatabase()))
                android.database.sqlite.SQLiteDatabase.openDatabase(legacy.path,null,0).use {
                    it.execSQL("CREATE TABLE unexpected(value TEXT)")
                }
                assertFalse(restore.compatibleSnapshot(template,latest,legacy,legacy.verifyCloudDatabase()))
                android.database.sqlite.SQLiteDatabase.openDatabase(legacy.path,null,0).use {
                    it.execSQL("DROP TABLE unexpected")
                }
            } finally { template.delete() }
        }
        val source = java.io.File.createTempFile("legacy",".mp4",context.cacheDir)
        val choice = ThresholdFrameChoice(context,12,"legacy",source)
        choice.select(111)
        val db=Room.databaseBuilder(context, AppDatabase::class.java,name).addMigrations(AppDatabase.MIGRATION_30_31).build()
        try {
            assertEquals(2L,db.aiPreferenceDao().active()?.version)
            assertEquals("DRAFT",db.aiPreferenceDao().profile(1)?.status)
            assertTrue(db.aiPreferenceDao().isExcluded("excluded-record"))
            assertEquals(111L,ThresholdFrameChoice(context,12,"legacy",source).time)
            if(version>=43) {
                if(version==45) assertEquals("original",db.attributionDao().annotation("legacy"))
                assertEquals(setOf(9L),db.attributionDao().current("explicit").attribution().ids.toSet())
                assertNull(db.attributionDao().current("inferred"))
                assertNull(db.attributionDao().current("unmarked"))
            }
            val dao=db.thresholdVideoDao()
            assertEquals(0,dao.used("batch"))
            val row=ThresholdVideoCheck(1,"v","batch",12,"属性","h",true,false,"排队中","疑点")
            assertTrue(ThresholdReviewQueue.reserve(db,row,3))
            assertFalse(ThresholdReviewQueue.reserve(db,row,3))
            val granted=(2L..12L).map { id -> async(Dispatchers.IO) {
                ThresholdReviewQueue.reserve(db,row.copy(analysisId=id,videoId="v$id"),3)
            } }.awaitAll()
            assertEquals(2,granted.count { it })
            assertEquals(3,dao.used("batch"))
            assertEquals(1,dao.begin(1))
            dao.interrupt()
            assertTrue(dao.get(1)!!.status.contains("计费"))
            assertEquals(0,dao.begin(1))
            dao.decide(1,"跳过")
            assertEquals(0,dao.finish(1,"复核完成","迟到","达标",100,""))
            assertEquals("跳过",dao.get(1)?.decision)
            assertEquals(3,dao.used("batch"))
        } finally {
            db.close()
            choice.select(null)
            source.delete()
            context.deleteDatabase(name)
        }
    }
}
