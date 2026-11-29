package com.blitz.downloader.data.db

import androidx.room.*

// 待重查的行仍属于原扫描，已有的同名冲突线索在这一批重新核对前继续有效。
private const val RECHECK_SUFFIX = ":recheck"

/** 匹配分页仅读文本字段，不把媒体 URL 和图集缓存载入内存。 */
data class IndexedRecoveryItem(
    val awemeId: String, val sourcePosition: Long, val description: String, val authorNickname: String,
    val authorSecUserId: String, val createTime: Long, val isPhoto: Boolean, val userDigged: Int, val collectStat: Int,
    val recoveryDetailJson: String?, val recoveryScope: String?, val recoveryObservedAt: Long?, val matchedScan: String?,
)

data class IndexedAuthorHint(val authorSecUserId: String, val authorNickname: String, val works: Int)

/** 一条旧作品线索可以对应多个带编号的文件，恢复其中一个文件后仍能查看其余线索。 */
@Entity(tableName = "liked_recovery_hint", primaryKeys = ["sourceKey","awemeId","logicalPath"],
    foreignKeys = [ForeignKey(entity = LikedListIndexItemEntity::class,
        parentColumns = ["sourceKey","awemeId"], childColumns = ["sourceKey","awemeId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index(value = ["logicalPath"])])
data class LikedRecoveryHint(val sourceKey: String, val awemeId: String, val logicalPath: String)

@Dao
interface LikedRecoveryDao {
    @Query("""SELECT awemeId,sourcePosition,description,authorNickname,authorSecUserId,createTime,
        isPhoto,userDigged,collectStat,recoveryDetailJson,recoveryScope,recoveryObservedAt,matchedScan
        FROM liked_list_index_item WHERE sourceKey=:source AND sourcePosition>:after AND sourcePosition<:end
        AND (matchedScan IS NOT :scan OR (:includeHints AND EXISTS(SELECT 1 FROM liked_recovery_hint h
            WHERE h.sourceKey=liked_list_index_item.sourceKey AND h.awemeId=liked_list_index_item.awemeId)))
        AND (recoveryObservedAt IS NULL OR (recoveryScope=:scope AND recoveryObservedAt<=:started))
        ORDER BY sourcePosition LIMIT :limit""")
    suspend fun page(source: String, scan: String, scope: String, after: Long, end: Long, started: Long,
                     includeHints: Boolean, limit: Int): List<IndexedRecoveryItem>

    @Query("""UPDATE liked_list_index_item SET matchedScan=:scan || '$RECHECK_SUFFIX'
        WHERE sourceKey=:source AND sourcePosition<:end AND matchedScan=:scan
        AND (recoveryObservedAt IS NULL OR (recoveryScope=:scope AND recoveryObservedAt<=:started))""")
    suspend fun queueRematch(source: String, scan: String, scope: String, end: Long, started: Long)

    @Query("SELECT awemeId FROM downloaded_videos WHERE restoredFromFiles=1 AND awemeId IN (:ids)")
    suspend fun restoredIds(ids: List<String>): List<String>

    @Query("""UPDATE liked_list_index_item SET matchedScan=:scan WHERE sourceKey=:source
        AND awemeId=:id AND sourcePosition=:position AND recoveryObservedAt IS :observedAt""")
    suspend fun mark(source: String, id: String, position: Long, observedAt: Long?, scan: String): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun addHints(rows: List<LikedRecoveryHint>)

    @Query("DELETE FROM liked_recovery_hint WHERE sourceKey=:source AND awemeId IN (:ids)")
    suspend fun clearHints(source: String, ids: List<String>)

    @Query("""SELECT DISTINCT h.awemeId FROM liked_recovery_hint h JOIN liked_list_index_item i
        ON i.sourceKey=h.sourceKey AND i.awemeId=h.awemeId WHERE h.logicalPath=:path
        AND i.matchedScan IN (:scan, :scan || '$RECHECK_SUFFIX')
        AND NOT EXISTS(SELECT 1 FROM downloaded_videos d WHERE d.awemeId=h.awemeId)""")
    suspend fun claimants(scan: String, path: String): List<String>

    @Query("""SELECT i.authorSecUserId, MAX(i.authorNickname) AS authorNickname, COUNT(*) AS works
        FROM liked_list_index_item i WHERE i.sourceKey=:source AND i.matchedScan IN (:scan, :scan || '$RECHECK_SUFFIX')
        AND EXISTS(SELECT 1 FROM liked_recovery_hint h JOIN media_recovery_file f ON f.sessionId=:session
            AND f.logicalPath=h.logicalPath AND f.referenced=0 WHERE h.sourceKey=i.sourceKey AND h.awemeId=i.awemeId)
        AND NOT EXISTS(SELECT 1 FROM downloaded_videos d WHERE d.awemeId=i.awemeId)
        GROUP BY i.authorSecUserId, CASE WHEN i.authorSecUserId='' THEN i.authorNickname ELSE '' END
        ORDER BY works DESC,authorNickname,i.authorSecUserId LIMIT :limit OFFSET :offset""")
    suspend fun authors(source: String, scan: String, session: String, limit: Int, offset: Int): List<IndexedAuthorHint>
}
