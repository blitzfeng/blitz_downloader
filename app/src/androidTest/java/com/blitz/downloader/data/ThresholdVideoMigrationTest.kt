package com.blitz.downloader.data

import android.content.ContextWrapper
import androidx.room.Room
import com.blitz.downloader.BlitzApp
import com.blitz.downloader.data.db.DatabaseBackupManager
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
    fun version42KeepsStateAndInterruptsInFlightOnly() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val name = "video-migration.db"
        context.deleteDatabase(name)
        val schema = JSONObject(instrumentation.context.assets.open(
            "com.blitz.downloader.data.db.AppDatabase/42.json",
        ).bufferedReader().use { it.readText() }).getJSONObject("database")
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(42) {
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
                        db.execSQL("INSERT INTO ai_reference_exclusion VALUES ('excluded-record', 123)")
                        db.execSQL("INSERT INTO ai_preference_rule_profile VALUES (1,null,'DRAFT','[]','{}','{}','{}',1,null)")
                        db.execSQL("INSERT INTO ai_preference_rule_profile VALUES (2,null,'ACTIVE','[]','{}','{}','{}',2,3)")
                    }
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build())
        helper.writableDatabase
        helper.close()
        val source = java.io.File.createTempFile("legacy",".mp4",context.cacheDir)
        val choice = ThresholdFrameChoice(context,12,"legacy",source)
        choice.select(111)
        val db=Room.databaseBuilder(context, AppDatabase::class.java,name).addMigrations(AppDatabase.MIGRATION_30_31).build()
        try {
            assertEquals(2L,db.aiPreferenceDao().active()?.version)
            assertEquals("DRAFT",db.aiPreferenceDao().profile(1)?.status)
            assertTrue(db.aiPreferenceDao().isExcluded("excluded-record"))
            assertEquals(111L,ThresholdFrameChoice(context,12,"legacy",source).time)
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
