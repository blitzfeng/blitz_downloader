package com.blitz.downloader.data.db

import androidx.room.*
import androidx.room.migration.AutoMigrationSpec
import androidx.sqlite.db.SupportSQLiteDatabase
import com.blitz.downloader.model.*
import kotlinx.coroutines.flow.Flow

@Entity(tableName="threshold_attribution")
data class AttributionRow(@PrimaryKey val video: String, val revision: Long, val payload: String, val analysis: Long? = null)

@Entity(tableName="threshold_member",primaryKeys=["video","tag"],indices=[Index("tag","role")])
data class AttributionMember(val video: String,val tag: Long,val role: String,val percent: Int?)

@Entity(tableName="threshold_action",indices=[Index("video"),Index("analysis")])
data class AttributionAction(@PrimaryKey(autoGenerate=true) val id: Long=0, val video: String, val analysis: Long?,
    val prior: String, val payload: String, val verdict: String, val revision: Long, val undone: Boolean=false)

@Entity(tableName="threshold_draft")
data class AttributionDraft(@PrimaryKey val analysis: Long,val video: String,val payload: String,val revision: Long)

@Entity(tableName="composite_annotation")
data class CompositeAnnotation(@PrimaryKey val video: String,val payload: String)

@Entity(tableName="lead_annotation",primaryKeys=["scope","video"])
data class LeadAnnotation(val scope:Long,val video:String,val payload:String)

// 删除最高 ID 后也不让新属性继承原属性的范围、学习依据和历史归因。
@Entity(tableName="retired_tag")
data class RetiredTag(@PrimaryKey val id:Long)

@Dao
interface AttributionDao {
    @Query("SELECT video,payload FROM lead_annotation WHERE scope=:scope")
    suspend fun annotations(scope:Long):List<CompositeAnnotation>
    @Query("SELECT payload FROM lead_annotation WHERE scope=:scope AND video=:video")
    suspend fun annotation(scope:Long,video:String):String?
    @Query("DELETE FROM lead_annotation WHERE scope=:scope")
    suspend fun resetAnnotations(scope:Long)
    @Upsert suspend fun annotateLead(row:LeadAnnotation)
    @Upsert suspend fun retire(row:RetiredTag)
    @Query("SELECT * FROM threshold_attribution WHERE video=:video") suspend fun current(video:String): AttributionRow?
    @Query("SELECT * FROM threshold_attribution") suspend fun all(): List<AttributionRow>
    @Query("SELECT video FROM threshold_member WHERE tag=:tag") suspend fun involving(tag:Long):List<String>
    @Upsert suspend fun put(row:AttributionRow)
    @Query("DELETE FROM threshold_member WHERE video=:video") suspend fun clear(video:String)
    @Insert suspend fun members(rows:List<AttributionMember>)
    @Insert suspend fun record(row:AttributionAction)
    @Query("SELECT * FROM threshold_action WHERE video=:video AND undone=0 ORDER BY id DESC LIMIT 1")
    suspend fun latest(video:String): AttributionAction?
    @Query("SELECT * FROM threshold_action WHERE undone=0 ORDER BY id DESC")
    fun actions():Flow<List<AttributionAction>>
    @Query("UPDATE threshold_action SET undone=1 WHERE id=:id") suspend fun undo(id:Long)
    @Upsert suspend fun save(draft:AttributionDraft)
    @Query("SELECT * FROM threshold_draft WHERE analysis=:id") suspend fun draft(id:Long):AttributionDraft?
    @Query("DELETE FROM threshold_draft WHERE analysis=:id") suspend fun discard(id:Long)
    @Query("DELETE FROM threshold_draft WHERE analysis NOT IN (SELECT analysisId FROM ai_tag_suggestion_pending)") suspend fun prune()
    @Query("SELECT payload FROM composite_annotation WHERE video=:video") suspend fun annotation(video:String):String?
    @Upsert suspend fun annotate(row:CompositeAnnotation)
    @Query("SELECT * FROM composite_annotation") suspend fun annotations():List<CompositeAnnotation>
    @Query("DELETE FROM composite_annotation") suspend fun resetAnnotations()
}

// 只迁移单一、仍匹配已保存标签且有明确人工记录的正例。历史建议不参与推断。
class AttributionMigration: AutoMigrationSpec {
    override fun onPostMigrate(db: SupportSQLiteDatabase) {
        db.query("""SELECT e.videoId,min(e.tagId) FROM tag_threshold_learning_example e
            JOIN tags t ON t.id=e.tagId AND t.categoryOnly=0 AND t.id>0
            JOIN video_tags a ON a.awemeId=e.videoId AND a.tagName=t.tagName
            JOIN video_tags m ON m.awemeId=e.videoId AND m.tagName='夯'
            WHERE e.kind='REVIEW' AND e.positive=1 AND t.tagName!='夯'
            GROUP BY e.videoId HAVING count(*)=1""").use { rows ->
            while(rows.moveToNext()) {
                val video=rows.getString(0)
                val tag=rows.getLong(1)
                val json=PreferenceJson.encode(Attribution.single(tag,"历史确认"))
                db.execSQL("INSERT INTO threshold_attribution(video,revision,payload) VALUES (?,1,?)",arrayOf(video,json))
                db.execSQL("INSERT INTO threshold_member(video,tag,role) VALUES (?,?,'')",arrayOf(video,tag))
            }
        }
    }
}
