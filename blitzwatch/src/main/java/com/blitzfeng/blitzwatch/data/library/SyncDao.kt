package com.blitzfeng.blitzwatch.data.library

import androidx.room.*
import kotlinx.coroutines.flow.Flow

// 空间首次绑定后不可替换，切回原授权才可继续。只有成功应用整页才推进 cursor。
@Entity
internal data class SyncPosition(@PrimaryKey val localId: String, val space: String, val generation: String,
    val cursor: Long, val success: Long? = null, val backup: String = "", val isolated: Boolean = false,
    val bindingRevision: Long = 0)

// 仅在隔离切换时重建弹层，不因普通拉取、备份状态变化丢失草稿。
internal data class ListBinding(val isolated: Boolean = false, val bindingRevision: Long = 0)

@Entity(primaryKeys = ["localId", "playlistId"])
internal data class ConfirmedList(val localId: String, val playlistId: String, val version: Long,
    val name: String, val manual: Long, val deletionEpoch: Long, val deletedAt: Long?, val conflictOf: String?)

@Entity(primaryKeys = ["localId", "playlistId", "ordinal"])
internal data class ConfirmedItem(val localId: String, val playlistId: String, val ordinal: Int,
    val videoId: String, val relation: String)

// 业务载荷直接使用不可变的 P5 参数行。冻结后绝不再调整基础或成员。
@Entity(foreignKeys = [ForeignKey(PendingEdit::class, ["operationId"], ["operationId"], onDelete = ForeignKey.CASCADE)])
internal data class Submission(@PrimaryKey val operationId: String, val generation: String, val problem: String? = null,
    val basisEpoch: Long? = null)

@Entity(indices = [Index("localId", "sequence")])
internal data class SyncRecord(@PrimaryKey(autoGenerate = true) val sequence: Long = 0, val localId: String,
    val at: Long, val reason: String, val summary: String)

internal data class ListTotals(
    val isolated: Boolean, val binding: Long, val success: Long?, val backup: String?,
    val total: Int, val pending: Int, val conflicts: Int, val latest: String?,
)

@Dao
internal interface SyncDao {
    // 同一条查询读取隔离标志和统计，不在设置总览加载成员、封面或整份日志。
    @Query("""SELECT coalesce(p.isolated, 0) AS isolated, coalesce(p.bindingRevision, 0) AS binding,
        p.success, p.backup,
        (SELECT count(*) FROM playlists WHERE localId=:id) AS total,
        (SELECT count(*) FROM sync_operations WHERE localId=:id) AS pending,
        (SELECT count(*) FROM ConfirmedList WHERE localId=:id AND conflictOf IS NOT NULL) AS conflicts,
        (SELECT summary FROM SyncRecord WHERE localId=:id ORDER BY sequence DESC LIMIT 1) AS latest
        FROM (SELECT :id AS localId) l LEFT JOIN SyncPosition p ON l.localId=p.localId""")
    fun totals(id: String): Flow<ListTotals>


    @Query("SELECT * FROM SyncPosition WHERE localId=:id") suspend fun position(id: String): SyncPosition?
    @Query("SELECT * FROM SyncPosition WHERE localId=:id") fun observe(id: String): Flow<SyncPosition?>
    @Query("SELECT isolated, bindingRevision FROM SyncPosition WHERE localId=:id")
    fun binding(id: String): Flow<ListBinding?>
    @Query("UPDATE playlists SET revision=revision+1 WHERE localId=:id")
    suspend fun invalidatePreviews(id: String)
    @Upsert suspend fun write(value: SyncPosition)
    @Query("SELECT * FROM ConfirmedList WHERE localId=:id") suspend fun lists(id: String): List<ConfirmedList>
    @Query("SELECT * FROM ConfirmedList WHERE localId=:id AND playlistId=:list")
    suspend fun confirmed(id: String, list: String): ConfirmedList?
    @Query("SELECT * FROM ConfirmedItem WHERE localId=:id AND playlistId=:list ORDER BY ordinal")
    suspend fun members(id: String, list: String): List<ConfirmedItem>
    @Upsert suspend fun write(value: ConfirmedList)
    @Insert suspend fun write(rows: List<ConfirmedItem>)
    @Query("DELETE FROM ConfirmedList WHERE localId=:id AND playlistId=:list")
    suspend fun forget(id: String, list: String)
    @Query("DELETE FROM ConfirmedItem WHERE localId=:id AND playlistId=:list")
    suspend fun clearConfirmed(id: String, list: String)
    @Query("DELETE FROM playlist_items WHERE localId=:id AND playlistId=:list AND (ordinal IS NOT NULL OR :all)")
    suspend fun clearItems(id: String, list: String, all: Boolean = false)
    @Query("DELETE FROM playlists WHERE localId=:id AND playlistId=:list")
    suspend fun remove(id: String, list: String)
    @Query("UPDATE playlists SET activeName=NULL WHERE localId=:id AND playlistId=:list")
    suspend fun release(id: String, list: String)
    @Query("SELECT * FROM Submission WHERE operationId=:op") suspend fun frozen(op: String): Submission?
    @Upsert suspend fun write(value: Submission)
    @Query("DELETE FROM sync_operations WHERE localId=:id AND operationId=:op")
    suspend fun acknowledge(id: String, op: String): Int
    @Query("UPDATE sync_operations SET baseVersion=:version WHERE operationId=:op")
    suspend fun advance(op: String, version: Long)
    @Query("SELECT max(sequence) FROM sync_operations WHERE localId=:id") fun latest(id: String): Flow<Long?>
    @Query("""SELECT * FROM SyncRecord WHERE localId=:id
        AND NOT EXISTS (SELECT 1 FROM SyncPosition WHERE localId=:id AND isolated=1)
        ORDER BY sequence DESC LIMIT 30""")
    fun history(id: String): Flow<List<SyncRecord>>
    @Insert suspend fun log(record: SyncRecord)
    @Query("DELETE FROM SyncRecord WHERE localId=:id AND sequence NOT IN (SELECT sequence FROM SyncRecord WHERE localId=:id ORDER BY sequence DESC LIMIT 30)")
    suspend fun trim(id: String)
}
