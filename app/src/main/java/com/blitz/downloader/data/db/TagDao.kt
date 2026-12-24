package com.blitz.downloader.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface TagDao {

    /** 新建标签；若已存在则忽略（幂等）。 */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(tag: TagEntity)

    /** 批量新建标签；已存在的自动跳过。 */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertAll(tags: List<TagEntity>)

    /** 删除标签名称（调用方需同步删除 video_tags 中的关联行）。 */
    @Query("DELETE FROM tags WHERE tagName = :tagName")
    suspend fun delete(tagName: String)

    /** 重命名标签（仅更新标签名册；调用方需同步更新 video_tags）。 */
    @Query("UPDATE tags SET tagName = :newName WHERE tagName = :oldName")
    suspend fun rename(oldName: String, newName: String)

    /** 返回所有标签名，按 [TagEntity.sortOrder] 升序（相同时按字典序）。 */
    @Query("SELECT tagName FROM tags ORDER BY sortOrder ASC, tagName ASC")
    suspend fun getAll(): List<String>

    @Query("SELECT tagName FROM tags WHERE categoryOnly = 0 ORDER BY sortOrder ASC, tagName ASC")
    suspend fun getAssignableNames(): List<String>

    @Query("SELECT tagName FROM tags WHERE categoryOnly = 1")
    suspend fun getCategoryOnlyNames(): List<String>

    @Query("SELECT tagName FROM tags WHERE categoryOnly = 1 ORDER BY tagName")
    fun observeCategoryOnlyNames(): Flow<List<String>>

    @Query("SELECT categoryOnly FROM tags WHERE tagName = :tagName")
    suspend fun isCategoryOnly(tagName: String): Boolean?

    @Query("""
        UPDATE tags SET description = :description, enableAi = :enableAi, isExclusive = :isExclusive,
            categoryOnly = :categoryOnly,
            aiFrequencyEnabled = CASE WHEN parentTagName = '' THEN COALESCE(:aiFrequencyEnabled, aiFrequencyEnabled)
                                      ELSE aiFrequencyEnabled END,
            preferFrequentChildren = COALESCE(:preferFrequentChildren, preferFrequentChildren)
        WHERE tagName = :tagName
    """)
    suspend fun updateConfiguration(
        tagName: String, description: String, enableAi: Boolean, isExclusive: Boolean,
        categoryOnly: Boolean, aiFrequencyEnabled: Boolean?, preferFrequentChildren: Boolean?,
    )

    /** 返回所有标签实体，按 sortOrder 升序，供管理页展示与重排序使用。 */
    @Query("SELECT * FROM tags ORDER BY sortOrder ASC, tagName ASC")
    suspend fun getAllEntities(): List<TagEntity>

    /** 查询当前最大 sortOrder；表为空时返回 -1，新标签应使用 MAX+1。 */
    @Query("SELECT COALESCE(MAX(sortOrder), -1) FROM tags")
    suspend fun getMaxSortOrder(): Int

    /** 更新单个标签的排序值。 */
    @Query("UPDATE tags SET sortOrder = :sortOrder WHERE tagName = :tagName")
    suspend fun updateSortOrder(tagName: String, sortOrder: Int)

    /** 判断标签名是否已存在。 */
    @Query("SELECT COUNT(*) FROM tags WHERE tagName = :tagName")
    suspend fun exists(tagName: String): Int

    /** 单个标签当前的上级标签名；标签不存在时返回 null，存在但无上级时返回空字符串。 */
    @Query("SELECT parentTagName FROM tags WHERE tagName = :tagName")
    suspend fun getParentTagName(tagName: String): String?

    /** 以 [tagName] 为上级的直接子标签列表。 */
    @Query("SELECT tagName FROM tags WHERE parentTagName = :tagName")
    suspend fun getChildren(tagName: String): List<String>

    /** 设置或清除单个标签的上级（传空字符串即清除）。 */
    @Query("UPDATE tags SET parentTagName = :parentTagName WHERE tagName = :tagName")
    suspend fun updateParentTagName(tagName: String, parentTagName: String)

    /**
     * 把所有以 [oldParent] 为上级的标签，批量改成以 [newParent] 为上级。
     * 重命名标签时同步引用（[newParent] 传新名字）、删除标签时清空引用（[newParent] 传空字符串）。
     */
    @Query("UPDATE tags SET parentTagName = :newParent WHERE parentTagName = :oldParent")
    suspend fun reassignChildren(oldParent: String, newParent: String)

    /** 查询当前最大 [TagEntity.id]；表为空或全部未分配时返回 0，新标签应使用 MAX+1。 */
    @Query("SELECT COALESCE(MAX(id), 0) FROM (SELECT id FROM tags UNION ALL SELECT id FROM retired_tag)")
    suspend fun getMaxId(): Long

    /** 更新单个标签的稳定数值标识（[TagEntity.id]）。 */
    @Query("UPDATE tags SET id = :id WHERE tagName = :tagName")
    suspend fun updateId(tagName: String, id: Long)

    /** 尚未分配 id（迁移前的历史标签）的标签名，按 [TagEntity.sortOrder] 升序——供「补齐标签 ID」按分配顺序读取。 */
    @Query("SELECT tagName FROM tags WHERE id = 0 ORDER BY sortOrder ASC, tagName ASC")
    suspend fun getTagNamesWithoutId(): List<String>

    /** 更新单个标签的描述文本，辅助 `ai-tag-suggestions` 的 AI 建议理解标签判断标准。 */
    @Query("UPDATE tags SET description = :description WHERE tagName = :tagName")
    suspend fun updateDescription(tagName: String, description: String)

    /** 更新单个标签映射的抖音收藏夹名称列表（以分号分隔）。 */
    @Query("UPDATE tags SET collectFolderNames = :collectFolderNames WHERE tagName = :tagName")
    suspend fun updateCollectFolderNames(tagName: String, collectFolderNames: String)

    /** 单个标签当前映射的收藏夹名称列表；不存在时返回 null。 */
    @Query("SELECT collectFolderNames FROM tags WHERE tagName = :tagName")
    suspend fun getCollectFolderNames(tagName: String): String?

    /** 查询所有配置了收藏夹映射的标签及映射关系。 */
    @Query("SELECT tagName, collectFolderNames FROM tags WHERE collectFolderNames != ''")
    suspend fun getAllCollectFolderMappings(): List<TagCollectFolderMappingRow>

    /** 更新单个标签的 AI 分析参与状态。 */
    @Query("UPDATE tags SET enableAi = :enableAi WHERE tagName = :tagName")
    suspend fun updateEnableAi(tagName: String, enableAi: Boolean)

    /** 更新单个标签的互斥单选状态。 */
    @Query("UPDATE tags SET isExclusive = :isExclusive WHERE tagName = :tagName")
    suspend fun updateIsExclusive(tagName: String, isExclusive: Boolean)
}

/**
 * 标签与收藏夹映射的数据行，仅包含标签名和收藏夹名称列表（分号分隔）。
 */
data class TagCollectFolderMappingRow(
    val tagName: String,
    val collectFolderNames: String,
)

