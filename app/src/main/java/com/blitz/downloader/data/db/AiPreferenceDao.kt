package com.blitz.downloader.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface AiPreferenceDao {
    @Query("""
        SELECT v.awemeId FROM downloaded_videos v
        WHERE (:after IS NULL OR v.awemeId > :after)
          AND NOT EXISTS (SELECT 1 FROM ai_reference_exclusion e WHERE e.awemeId = v.awemeId)
          AND (EXISTS (SELECT 1 FROM ai_preference_case c WHERE c.awemeId = v.awemeId)
               OR EXISTS (SELECT 1 FROM video_tag_feedback f WHERE f.awemeId = v.awemeId)
               OR EXISTS (SELECT 1 FROM tag_threshold_learning_example p WHERE p.videoId = v.awemeId)
               OR EXISTS (SELECT 1 FROM tag_threshold_examples t WHERE t.upperVideoId = v.awemeId OR t.lowerVideoId = v.awemeId))
        ORDER BY v.awemeId LIMIT :limit
    """)
    suspend fun casePage(after: String?, limit: Int): List<String>

    @Query("SELECT EXISTS(SELECT 1 FROM ai_reference_exclusion WHERE awemeId = :id)")
    suspend fun isExcluded(id: String): Boolean

    @Query("SELECT * FROM ai_preference_case WHERE awemeId = :id")
    suspend fun findCase(id: String): AiPreferenceCaseEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveCase(row: AiPreferenceCaseEntity)

    @Query("SELECT * FROM video_tag_feedback WHERE awemeId = :id AND analysisId = (SELECT MAX(analysisId) FROM video_tag_feedback WHERE awemeId = :id) ORDER BY tagId, id")
    suspend fun latestFeedback(id: String): List<VideoTagFeedbackEntity>

    @Query("SELECT * FROM video_visual_feature WHERE analysisId = :id ORDER BY id DESC LIMIT 1")
    suspend fun visual(id: Long): VideoVisualFeatureEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveRun(run: AiPreferenceRunEntity)

    @Query("SELECT * FROM ai_preference_learning_run WHERE runId = :id")
    suspend fun run(id: String): AiPreferenceRunEntity?

    @Query("SELECT status FROM ai_preference_learning_run WHERE runId = :id")
    suspend fun runStatus(id: String): String?

    // 仅移除失效的任务入口，保留视频证据节点和版本依赖。
    @Query("UPDATE ai_preference_learning_run SET status = 'DISMISSED' WHERE status = 'STALE' AND (:id IS NULL OR runId = :id)")
    suspend fun dismissExpired(id: String?): Int

    @Query("SELECT * FROM ai_preference_learning_run WHERE status != 'DISMISSED' ORDER BY createdAtMillis DESC")
    fun observeRuns(): Flow<List<AiPreferenceRunEntity>>

    @Query("""
        UPDATE ai_preference_learning_run SET status = 'RUNNING', lastError = NULL, updatedAtMillis = :now
        WHERE runId = :id AND status IN ('PLANNED', 'QUEUED', 'FAILED', 'CANCELLED', 'INTERRUPTED')
    """)
    suspend fun beginRun(id: String, now: Long): Int

    @Query("""
        UPDATE ai_preference_learning_run SET status = 'INTERRUPTED', lastError = '学习服务已中断，完成的批次已保留'
        WHERE status IN ('RUNNING', 'MERGING')
    """)
    suspend fun interruptRuns()

    @Query("UPDATE ai_preference_learning_run SET status = 'INTERRUPTED', lastError = '队列已停止，此项尚未发送' WHERE status = 'QUEUED'")
    suspend fun stopQueue()

    @Query("UPDATE ai_preference_learning_run SET status = 'CANCELLED', lastError = '本次未发送' WHERE runId = :id AND status = 'QUEUED'")
    suspend fun cancelQueued(id: String)

    @Query("UPDATE ai_preference_learning_node SET status = 'UNCERTAIN' WHERE status = 'RUNNING'")
    suspend fun interruptNodes()

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveNode(node: AiPreferenceNodeEntity)

    @Query("SELECT * FROM ai_preference_learning_node WHERE runId = :id ORDER BY nodeId")
    suspend fun nodes(id: String): List<AiPreferenceNodeEntity>

    @Query("SELECT nodeId FROM ai_preference_learning_node WHERE runId = :id AND stage = 'LEAF' ORDER BY nodeId")
    suspend fun leafNodeIds(id: String): List<String>

    @Query("SELECT inputJson FROM ai_preference_learning_node WHERE nodeId = :nodeId AND stage = 'LEAF'")
    suspend fun leafInput(nodeId: String): String?

    @Query("SELECT * FROM ai_preference_learning_node WHERE nodeId = :nodeId")
    suspend fun node(nodeId: String): AiPreferenceNodeEntity?

    @Query("SELECT * FROM ai_preference_learning_node WHERE runId = :id AND inputHash = :hash AND stage = 'MERGE'")
    suspend fun mergeNode(id: String, hash: String): AiPreferenceNodeEntity?

    @Query("UPDATE ai_preference_learning_node SET status = :status WHERE runId = :id AND status = 'RUNNING'")
    suspend fun finishRunningNodes(id: String, status: String)

    @Query("SELECT EXISTS(SELECT 1 FROM ai_preference_learning_node WHERE runId = :id AND status = 'UNCERTAIN')")
    suspend fun hasUncertainNode(id: String): Boolean

    @Query("SELECT diagnosticsJson FROM ai_preference_learning_node WHERE runId = :id AND diagnosticsJson IS NOT NULL ORDER BY nodeId")
    suspend fun diagnostics(id: String): List<String>

    @Query("SELECT COUNT(*) FROM ai_preference_learning_node WHERE runId = :id")
    suspend fun nodeCount(id: String): Int

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveProfile(profile: AiPreferenceRuleProfileEntity): Long

    @Query("SELECT * FROM ai_preference_rule_profile WHERE version = :version AND status != 'DELETED'")
    suspend fun profile(version: Long): AiPreferenceRuleProfileEntity?

    @Query("SELECT * FROM ai_preference_rule_profile WHERE status = 'ACTIVE' ORDER BY activatedAtMillis DESC, version DESC")
    suspend fun activeProfiles(): List<AiPreferenceRuleProfileEntity>

    @Query("SELECT * FROM ai_preference_rule_profile WHERE status = 'ACTIVE' ORDER BY activatedAtMillis DESC, version DESC LIMIT 1")
    suspend fun active(): AiPreferenceRuleProfileEntity?

    @Query("SELECT * FROM ai_preference_rule_profile WHERE activatedAtMillis IS NOT NULL AND status != 'DELETED' ORDER BY activatedAtMillis DESC, version DESC LIMIT 1")
    suspend fun lastActivated(): AiPreferenceRuleProfileEntity?

    @Query("SELECT * FROM ai_preference_rule_profile WHERE runId IS NOT NULL ORDER BY version DESC")
    fun observeProfiles(): Flow<List<AiPreferenceRuleProfileEntity>>

    @Query("SELECT * FROM ai_preference_rule_profile WHERE status IN ('DRAFT', 'ACTIVE', 'ARCHIVED')")
    suspend fun usableProfiles(): List<AiPreferenceRuleProfileEntity>

    @Query("SELECT * FROM ai_preference_learning_run WHERE status IN ('PLANNED', 'QUEUED', 'RUNNING', 'MERGING', 'FAILED', 'INTERRUPTED', 'CANCELLED')")
    suspend fun resumableRuns(): List<AiPreferenceRunEntity>

    @Query("UPDATE ai_preference_rule_profile SET status = 'ARCHIVED' WHERE status = 'ACTIVE'")
    suspend fun archiveActive()

    // 清除规则内容，只保留版本历史标记，避免删掉最后一个归档版后自动用回旧偏好摘要。
    @Query("""
        UPDATE ai_preference_rule_profile
        SET status = 'DELETED', runId = NULL, rulesJson = '[]', manifestJson = '{}',
            overridesJson = '{}', coverageJson = '{}'
        WHERE version = :version AND status = 'ARCHIVED'
    """)
    suspend fun deleteArchived(version: Long): Int

    @Query("SELECT rulesJson FROM ai_preference_rule_profile WHERE status = 'LEGACY' AND NOT EXISTS (SELECT 1 FROM ai_preference_rule_profile WHERE activatedAtMillis IS NOT NULL) LIMIT 1")
    suspend fun legacySummary(): String?
}
