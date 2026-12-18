package com.blitz.downloader.data.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "tag_threshold_examples")
data class TagThresholdExamples(
    @PrimaryKey val tagId: Long,
    val upperVideoId: String,
    val upperReason: String,
    val lowerVideoId: String,
    val lowerReason: String,
)

@Entity(tableName = "tag_threshold_review", indices = [Index("tagId")])
data class TagThresholdReview(
    @PrimaryKey val id: String,
    val tagId: Long,
    val tagName: String,
    val createdAtMillis: Long,
    val inputJson: String,
    val stepsJson: String = "{}",
    val selectedJson: String = "[]",
    val approvedJson: String? = null,
    val tagDeleted: Boolean = false,
    @ColumnInfo(defaultValue = "'[]'") val belowJson: String = "[]",
)

@Entity(tableName = "tag_threshold_learning_example",
    primaryKeys = ["tagId", "videoId", "kind"], indices = [Index("videoId")])
data class TagThresholdLearningExample(
    val tagId: Long,
    val videoId: String,
    val kind: String,
    val positive: Boolean,
    val reason: String,
) {
    companion object {
        const val EXCELLENT = "EXCELLENT"
        const val REVIEW = "REVIEW"
        const val UPPER_EXTRA = "UPPER_EXTRA"
        const val LOWER_EXTRA = "LOWER_EXTRA"
    }
}

data class ThresholdMainSource(val awemeId: String, val filePath: String)

private const val MAIN_SOURCES = """
    SELECT awemeId, filePath FROM downloaded_videos
    WHERE awemeId IN (SELECT upperVideoId FROM tag_threshold_examples
                     UNION SELECT lowerVideoId FROM tag_threshold_examples
                     UNION SELECT videoId FROM tag_threshold_learning_example
                     WHERE kind IN ('EXCELLENT', 'UPPER_EXTRA', 'LOWER_EXTRA'))
    ORDER BY awemeId
"""

@Dao
interface TagThresholdDao {
    @Query(MAIN_SOURCES)
    fun observeMainSources(): Flow<List<ThresholdMainSource>>

    @Query(MAIN_SOURCES)
    suspend fun mainSources(): List<ThresholdMainSource>

    @Query("SELECT * FROM tag_threshold_examples WHERE tagId = :tagId")
    suspend fun examples(tagId: Long): TagThresholdExamples?

    @Query("SELECT * FROM tag_threshold_examples ORDER BY tagId")
    suspend fun allExamples(): List<TagThresholdExamples>

    @Query("SELECT * FROM tag_threshold_examples WHERE upperVideoId = :videoId OR lowerVideoId = :videoId")
    suspend fun examplesUsing(videoId: String): List<TagThresholdExamples>

    @Query("SELECT * FROM tag_threshold_learning_example WHERE tagId = :tagId AND kind = 'EXCELLENT' ORDER BY videoId")
    suspend fun excellent(tagId: Long): List<TagThresholdLearningExample>

    @Query("SELECT * FROM tag_threshold_learning_example WHERE kind IN ('EXCELLENT', 'UPPER_EXTRA', 'LOWER_EXTRA') ORDER BY tagId, videoId, kind")
    suspend fun allReferences(): List<TagThresholdLearningExample>

    @Query("SELECT * FROM tag_threshold_learning_example WHERE tagId = :tagId AND kind IN ('EXCELLENT', 'UPPER_EXTRA', 'LOWER_EXTRA') ORDER BY videoId, kind")
    suspend fun references(tagId: Long): List<TagThresholdLearningExample>

    @Query("DELETE FROM tag_threshold_learning_example WHERE tagId = :tagId AND kind IN ('UPPER_EXTRA', 'LOWER_EXTRA')")
    suspend fun deleteSupplements(tagId: Long)

    @Query("SELECT * FROM tag_threshold_learning_example WHERE videoId = :videoId ORDER BY tagId, kind")
    suspend fun learningExamples(videoId: String): List<TagThresholdLearningExample>

    @Query("SELECT * FROM tag_threshold_learning_example WHERE tagId = :tagId AND videoId = :videoId AND kind = 'REVIEW'")
    suspend fun judgment(tagId: Long, videoId: String): TagThresholdLearningExample?

    @Query("DELETE FROM tag_threshold_learning_example WHERE tagId = :tagId AND videoId = :videoId AND kind = 'REVIEW'")
    suspend fun deleteJudgment(tagId: Long, videoId: String)

    @Query("DELETE FROM tag_threshold_learning_example WHERE tagId = :tagId AND kind = 'EXCELLENT'")
    suspend fun deleteExcellent(tagId: Long)

    @Query("DELETE FROM tag_threshold_learning_example WHERE tagId = :tagId")
    suspend fun deleteLearningExamples(tagId: Long)

    @Upsert
    suspend fun saveLearningExamples(examples: List<TagThresholdLearningExample>)

    @Upsert
    suspend fun saveExamples(examples: TagThresholdExamples)

    @Query("DELETE FROM tag_threshold_examples WHERE tagId = :tagId")
    suspend fun deleteExamples(tagId: Long)

    @Query("UPDATE tag_threshold_review SET tagDeleted = 1 WHERE tagId = :tagId")
    suspend fun markTagDeleted(tagId: Long)

    @Query("SELECT * FROM tag_threshold_review WHERE id = :id")
    suspend fun review(id: String): TagThresholdReview?

    @Query("SELECT * FROM tag_threshold_review ORDER BY createdAtMillis DESC")
    fun observeReviews(): Flow<List<TagThresholdReview>>

    @Upsert
    suspend fun saveReview(review: TagThresholdReview)
}
