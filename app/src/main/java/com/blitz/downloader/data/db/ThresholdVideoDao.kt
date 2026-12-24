package com.blitz.downloader.data.db

import androidx.room.*
import kotlinx.coroutines.flow.Flow

/** 每条初判只占一个名额。这里只存本地标识、依据和统计，不存上传授权或云端文件 ID。 */
@Entity(tableName = "threshold_video_check", indices = [Index("batchId")])
data class ThresholdVideoCheck(
    @PrimaryKey val analysisId: Long,
    val videoId: String,
    val batchId: String,
    val tagId: Long,
    val name: String,
    val fingerprint: String,
    val automatic: Boolean,
    val reserved: Boolean,
    val status: String,
    val question: String,
    val answer: String = "",
    val verdict: String = "",
    val decision: String = "",
    val waitMs: Long = 0,
    val activeMs: Long = 0,
    val metrics: String = "",
)

@Dao
interface ThresholdVideoDao {
    @Query("SELECT videoId FROM threshold_video_check WHERE analysisId IN (:ids)")
    suspend fun reviewVideos(ids: List<Long>): List<String>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(row: ThresholdVideoCheck): Long

    @Query("SELECT * FROM threshold_video_check WHERE analysisId=:id")
    suspend fun get(id: Long): ThresholdVideoCheck?

    @Query("SELECT * FROM threshold_video_check WHERE analysisId=:id")
    fun observe(id: Long): Flow<ThresholdVideoCheck?>

    @Query("SELECT * FROM threshold_video_check WHERE batchId=:batch ORDER BY analysisId")
    fun batch(batch: String): Flow<List<ThresholdVideoCheck>>

    @Query("SELECT * FROM threshold_video_check ORDER BY analysisId DESC LIMIT 500")
    fun recent(): Flow<List<ThresholdVideoCheck>>

    @Query("SELECT COUNT(*) FROM threshold_video_check WHERE batchId=:batch AND reserved=1")
    suspend fun used(batch: String): Int

    @Query("UPDATE threshold_video_check SET status='读取中' WHERE analysisId=:id AND status='排队中' AND decision=''")
    suspend fun begin(id: Long): Int

    @Query("""UPDATE threshold_video_check SET status=:status, answer=:answer, verdict=:verdict, waitMs=:ms, metrics=:metrics
        WHERE analysisId=:id AND status='读取中' AND decision=''""")
    suspend fun finish(id: Long, status: String, answer: String, verdict: String, ms: Long, metrics: String): Int

    @Query("""UPDATE threshold_video_check SET status=CASE WHEN status='读取中' THEN '请求中断，可能已计费，请人工判断'
        ELSE '请人工判断' END WHERE status IN ('排队中','读取中')""")
    suspend fun interrupt()

    @Query("""UPDATE threshold_video_check SET status=CASE WHEN status='读取中' THEN '已停止，可能已计费' WHEN status='排队中' THEN '转人工' ELSE status END,
        decision=:decision WHERE analysisId=:id""")
    suspend fun decide(id: Long, decision: String)

    @Query("""UPDATE threshold_video_check SET status=CASE WHEN status='读取中' THEN '已停止，可能已计费，请人工判断'
        ELSE '请人工判断' END WHERE analysisId=:id AND status IN ('排队中','读取中')""")
    suspend fun stop(id: Long)

    @Query("UPDATE threshold_video_check SET metrics=:metrics, waitMs=:ms WHERE analysisId=:id")
    suspend fun metrics(id: Long, metrics: String, ms: Long)

    @Query("UPDATE threshold_video_check SET activeMs=activeMs+:ms WHERE analysisId=:id")
    suspend fun addTime(id: Long, ms: Long)

    @Query("SELECT * FROM ai_preference_learning_node WHERE runId=:run AND stage='THRESHOLD_VIDEO' ORDER BY nodeId")
    suspend fun nodes(run: String): List<AiPreferenceNodeEntity>

    @Query("SELECT * FROM ai_preference_learning_node WHERE stage='THRESHOLD_VIDEO' AND status='SUCCEEDED' ORDER BY rowid DESC")
    fun learned(): Flow<List<AiPreferenceNodeEntity>>

    @Query("SELECT inputJson FROM ai_preference_learning_node WHERE stage='THRESHOLD_VIDEO' AND status='SUCCEEDED' ORDER BY rowid DESC")
    suspend fun learnedPlans(): List<String>

    @Query("DELETE FROM ai_preference_learning_node WHERE runId=:run AND stage='THRESHOLD_VIDEO' AND status='PENDING'")
    suspend fun unplan(run: String)
}
