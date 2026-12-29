package com.blitzfeng.blitzwatch.data.library

import androidx.room.*
import kotlinx.coroutines.flow.Flow

// 有效表的 activeName 等于 name，软删除后置空并释放唯一键。epoch 只在删除时递增。
@Entity(tableName = "playlists", primaryKeys = ["localId", "playlistId"],
    foreignKeys = [ForeignKey(Library::class, ["localId"], ["localId"])],
    indices = [Index("localId", "activeName", unique = true)])
internal data class Playlist(
    val localId: String, val playlistId: String, val name: String, val created: Long, val manual: Long,
    val activeName: String? = name, val revision: Long = 0, val serverVersion: Long? = null,
    val epoch: Long = 0, val played: Long? = null, val recent: Boolean = false, val autoOffline: Boolean = false,
)

// 每个授权库只保留本机最近成功新增视频的目标。与播放排序、服务端列表分别存储。
@Entity(tableName = "quick_targets",
    foreignKeys = [ForeignKey(Playlist::class, ["localId", "playlistId"], ["localId", "playlistId"],
        onDelete = ForeignKey.CASCADE)],
    indices = [Index("localId", "playlistId")])
internal data class QuickTarget(@PrimaryKey val localId: String, val playlistId: String)

// 不外键关联视频。保留最后一次移除的操作身份，防止旧撤销复活后来再次移除的关系。
@Entity(tableName = "playlist_items", primaryKeys = ["localId", "playlistId", "videoId"],
    foreignKeys = [ForeignKey(Playlist::class, ["localId", "playlistId"], ["localId", "playlistId"])],
    indices = [Index("localId", "playlistId", "ordinal")])
internal data class Membership(
    val localId: String, val playlistId: String, val videoId: String, val relation: String, val ordinal: Int?,
)

@Entity(tableName = "sync_operations",
    foreignKeys = [ForeignKey(Playlist::class, ["localId", "playlistId"], ["localId", "playlistId"])],
    indices = [Index("operationId", unique = true), Index("localId", "playlistId")])
internal data class PendingEdit(
    @PrimaryKey(autoGenerate = true) val sequence: Long = 0,
    val operationId: String, val localId: String, val playlistId: String, val baseVersion: Long?,
    val kind: String, val name: String? = null, val manual: Long? = null, val format: Int = 1,
)

@Entity(tableName = "sync_arguments", primaryKeys = ["operationId", "videoId"],
    foreignKeys = [ForeignKey(PendingEdit::class, ["operationId"], ["operationId"], onDelete = ForeignKey.CASCADE)])
internal data class EditArgument(
    val operationId: String, val videoId: String, val relation: String, val ordinal: Int?,
)

internal data class PlaylistSummary(
    val playlistId: String, val name: String, val created: Long, val manual: Long, val revision: Long,
    val played: Long?, val recent: Boolean, val deleted: Boolean, val count: Int, val autoOffline: Boolean,
    val pending: Int, val deletedAt: Long?, val conflictOf: String?, val problem: String?, val renameRestore: Boolean,
    @Embedded(prefix = "cover_") val cover: Cover?,
)

internal data class PlaylistVideo(
    val videoId: String, val relation: String, val title: String?, val author: String?, val available: Boolean?,
    @Embedded(prefix = "cover_") val cover: Cover?,
)

@Dao
internal interface PlaylistDao {
    @Query("""
        SELECT p.playlistId, p.name, p.created, p.manual, p.revision, p.played, p.recent, p.autoOffline,
            (SELECT count(*) FROM sync_operations o WHERE o.localId=p.localId AND o.playlistId=p.playlistId) AS pending,
            (SELECT s.problem FROM sync_operations o JOIN Submission s USING(operationId)
                WHERE o.localId=p.localId AND o.playlistId=p.playlistId AND s.problem IS NOT NULL LIMIT 1) AS problem,
            EXISTS(SELECT 1 FROM sync_operations o JOIN Submission s USING(operationId)
                WHERE o.localId=p.localId AND o.playlistId=p.playlistId AND o.kind='restore' AND s.problem='NAME'
                AND r.deletedAt IS NOT NULL AND o.baseVersion=r.version AND s.basisEpoch=r.deletionEpoch) AS renameRestore,
            r.conflictOf, CASE WHEN EXISTS(SELECT 1 FROM sync_operations o WHERE o.localId=p.localId
                AND o.playlistId=p.playlistId AND o.kind='delete') THEN NULL ELSE r.deletedAt END AS deletedAt,
            p.activeName IS NULL AS deleted, (SELECT count(*) FROM playlist_items i
            WHERE i.localId=p.localId AND i.playlistId=p.playlistId AND i.ordinal IS NOT NULL) AS count,
            c.path AS cover_path, c.sha256 AS cover_sha256, c.size AS cover_size
        FROM playlists p LEFT JOIN ConfirmedList r USING(localId,playlistId) LEFT JOIN media_assets c ON c.localId=p.localId AND c.role='cover' AND c.videoId=(
            SELECT i.videoId FROM playlist_items i JOIN videos v USING(localId, videoId)
            WHERE i.localId=p.localId AND i.playlistId=p.playlistId AND i.ordinal IS NOT NULL AND v.available=1
            ORDER BY i.ordinal LIMIT 1)
        WHERE p.localId=:id AND NOT EXISTS (SELECT 1 FROM SyncPosition WHERE localId=:id AND isolated=1)
        ORDER BY p.manual, p.playlistId
    """)
    fun observe(id: String): Flow<List<PlaylistSummary>>

    @Query("SELECT * FROM playlists WHERE localId=:id AND playlistId=:list")
    suspend fun find(id: String, list: String): Playlist?

    @Query("SELECT * FROM playlists WHERE localId=:id AND activeName IS NOT NULL ORDER BY manual, playlistId")
    suspend fun active(id: String): List<Playlist>

    @Query("SELECT coalesce(max(created),0)+1 FROM playlists WHERE localId=:id")
    suspend fun nextCreation(id: String): Long

    @Query("SELECT * FROM playlist_items WHERE localId=:id AND playlistId=:list ORDER BY ordinal")
    suspend fun items(id: String, list: String): List<Membership>

    @Query("""
        SELECT i.videoId, i.relation, v.title, a.name AS author, v.available,
            c.path AS cover_path, c.sha256 AS cover_sha256, c.size AS cover_size
        FROM playlist_items i LEFT JOIN videos v USING(localId, videoId)
        LEFT JOIN authors a ON a.localId=i.localId AND a.authorKey=v.authorKey
        LEFT JOIN media_assets c ON c.localId=i.localId AND c.videoId=i.videoId AND c.role='cover'
        WHERE i.localId=:id AND i.playlistId=:list AND i.ordinal IS NOT NULL ORDER BY i.ordinal
    """)
    suspend fun videos(id: String, list: String): List<PlaylistVideo>

    @Query("""SELECT i.* FROM playlist_items i JOIN playlists p USING(localId, playlistId)
        WHERE i.localId=:id AND i.videoId=:video AND p.activeName IS NOT NULL AND i.ordinal IS NOT NULL""")
    suspend fun memberships(id: String, video: String): List<Membership>

    @Query("SELECT * FROM sync_operations WHERE localId=:id ORDER BY sequence")
    suspend fun pending(id: String): List<PendingEdit>

    @Query("""SELECT a.* FROM sync_arguments a JOIN sync_operations o USING(operationId)
        WHERE o.localId=:id AND a.operationId=:op ORDER BY a.ordinal, a.videoId""")
    suspend fun arguments(id: String, op: String): List<EditArgument>

    @Upsert suspend fun rememberTarget(target: QuickTarget)

    @Query("""SELECT p.* FROM quick_targets t JOIN playlists p USING(localId, playlistId)
        WHERE t.localId=:id AND p.activeName IS NOT NULL""")
    suspend fun quickTarget(id: String): Playlist?

    @Query("DELETE FROM quick_targets WHERE localId=:id AND playlistId=:list")
    suspend fun forgetTarget(id: String, list: String)

    @Query("UPDATE playlists SET recent=0 WHERE localId=:id AND recent=1")
    suspend fun resetRecent(id: String)

    @Query("""UPDATE playlists SET recent=1, played=(SELECT coalesce(max(played),0)+1 FROM playlists WHERE localId=:id)
        WHERE localId=:id AND playlistId=:list""")
    suspend fun markRecent(id: String, list: String)

    @Upsert suspend fun write(list: Playlist)
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun writeItems(items: List<Membership>)
    @Insert suspend fun enqueue(edit: PendingEdit)
    @Delete suspend fun dropArguments(rows: List<EditArgument>)
    @Update suspend fun updateArguments(rows: List<EditArgument>)
    @Insert suspend fun arguments(rows: List<EditArgument>)
}
