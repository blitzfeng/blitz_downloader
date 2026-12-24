package com.blitz.downloader.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query

data class ThresholdRecord(val id: Long,val thresholdAudit: String?,val thresholdChoice: String?)

@androidx.room.Entity(tableName = "diagnostic_correction", primaryKeys = ["analysisUuid", "tagId"])
data class DiagnosticCorrection(
    val analysisUuid: String, val tagId: Long, val correctionUuid: String,
    val awemeId: String, val reason: String, val imagesJson: String,
    val learn: Boolean, val revoked: Boolean,
)

@Dao
interface VideoAiAnalysisDao {
    @Query("UPDATE video_ai_analysis SET thresholdChoice=:choice WHERE id=:id AND thresholdAudit IS NOT NULL")
    suspend fun recordChoice(id: Long,choice: String?)

    @Query("SELECT id,thresholdAudit,thresholdChoice FROM video_ai_analysis WHERE thresholdAudit IS NOT NULL ORDER BY id DESC LIMIT 500")
    fun audits(): kotlinx.coroutines.flow.Flow<List<ThresholdRecord>>

    @Query("SELECT id,thresholdAudit,thresholdChoice FROM video_ai_analysis WHERE id=:id AND thresholdAudit IS NOT NULL")
    fun audit(id: Long): kotlinx.coroutines.flow.Flow<ThresholdRecord?>

    @Query("SELECT * FROM video_ai_analysis WHERE id < :before ORDER BY id DESC LIMIT 50")
    suspend fun history(before: Long): List<VideoAiAnalysisEntity>

    @Insert(onConflict = androidx.room.OnConflictStrategy.REPLACE)
    suspend fun saveCorrection(row: DiagnosticCorrection)

    @Query("SELECT * FROM diagnostic_correction WHERE awemeId = :id")
    suspend fun corrections(id: String): List<DiagnosticCorrection>

    @Query("""SELECT c.* FROM diagnostic_correction c JOIN video_ai_analysis a
        ON a.analysisUuid=c.analysisUuid AND a.awemeId=c.awemeId
        JOIN video_tag_feedback f ON f.analysisId=a.id AND f.tagId=c.tagId AND f.awemeId=c.awemeId
        WHERE c.awemeId=:id AND c.learn AND NOT c.revoked AND f.kind='MISSED'
        ORDER BY a.id DESC""")
    suspend fun reviewedCorrections(id: String): List<DiagnosticCorrection>


    /** 插入一次分析记录，返回自增 [VideoAiAnalysisEntity.id]。 */
    @Insert
    suspend fun insert(analysis: VideoAiAnalysisEntity): Long

    /** 单次分析记录，供反馈写入时查回原始建议集合（[VideoAiAnalysisEntity.suggestedTagIds]）。 */
    @Query("SELECT * FROM video_ai_analysis WHERE id = :id")
    suspend fun getById(id: Long): VideoAiAnalysisEntity?

    /** 批量恢复审核页的结构化标签变更建议。 */
    @Query("SELECT * FROM video_ai_analysis WHERE id IN (:ids)")
    suspend fun getByIds(ids: List<Long>): List<VideoAiAnalysisEntity>

    /** 某视频的历史分析记录，按时间倒序。 */
    @Query("SELECT * FROM video_ai_analysis WHERE awemeId = :awemeId ORDER BY createdAtMillis DESC")
    suspend fun getByAwemeId(awemeId: String): List<VideoAiAnalysisEntity>
}
