package com.blitzfeng.blitzwatch.data.library

import androidx.room.*
import java.util.UUID

internal enum class DownloadStatus(val label: String) {
    QUEUED("排队中"), RUNNING("下载中"), PAUSED("已暂停"), WAITING("等待网络"),
    SPACE("空间不足，请清理后重试"), FAILED("下载失败"), CANCELLED("已取消")
}

@Entity(tableName = "download_tasks", primaryKeys = ["localId", "videoId"])
internal data class DownloadTask(
    @Embedded val asset: Asset, val manual: Boolean,
    val token: String = UUID.randomUUID().toString(),
    val status: DownloadStatus = DownloadStatus.QUEUED,
    val written: Long = 0, val error: String? = null,
)

@Entity(tableName = "offline_files", primaryKeys = ["localId", "videoId"])
internal data class OfflineFile(
    @Embedded val asset: Asset, val token: String, val title: String, val author: String,
    val publishedAtSec: Long?,
)

@Entity(tableName = "offline_exclusions", primaryKeys = ["localId", "videoId"])
internal data class Exclusion(val localId: String, val videoId: String)

internal fun Asset.sameVersion(other: Asset?) = other != null && localId == other.localId &&
    videoId == other.videoId && role == other.role && sha256 == other.sha256 && size == other.size

private const val AUTO = """SELECT DISTINCT i.videoId FROM playlist_items i JOIN playlists p USING(localId,playlistId)
    JOIN videos v USING(localId,videoId)
    WHERE i.localId=:id AND p.activeName IS NOT NULL AND p.autoOffline=1 AND i.ordinal IS NOT NULL
    AND v.available=1 AND NOT EXISTS (SELECT 1 FROM offline_exclusions e WHERE e.localId=i.localId AND e.videoId=i.videoId)"""

@Dao
internal interface OfflineDao {
    @Query(AUTO) fun sources(id: String): kotlinx.coroutines.flow.Flow<List<String>>
    @Query(AUTO) suspend fun automatic(id: String): List<String>
    @Query("SELECT EXISTS($AUTO AND i.videoId=:video)") suspend fun requested(id: String, video: String): Boolean
    @Query("SELECT videoId FROM offline_exclusions WHERE localId=:id") suspend fun excluded(id: String): List<String>
    @Query("DELETE FROM offline_exclusions WHERE localId=:id AND videoId=:video") suspend fun allow(id: String, video: String)
    @Upsert suspend fun exclude(row: Exclusion)

    @Query("SELECT m.* FROM media_assets m JOIN videos v USING(localId,videoId) WHERE m.localId=:id AND v.available=1 AND role='video'")
    suspend fun assets(id: String): List<Asset>
    @Query("SELECT * FROM download_tasks WHERE localId=:id ORDER BY rowid") suspend fun tasks(id: String): List<DownloadTask>
    @Query("SELECT * FROM download_tasks WHERE localId=:id AND videoId=:video") suspend fun task(id: String, video: String): DownloadTask?
    @Upsert suspend fun save(task: DownloadTask)
    @Delete suspend fun drop(task: DownloadTask)
    @Query("SELECT videoId FROM offline_files WHERE localId=:id ORDER BY rowid") suspend fun fileIds(id: String): List<String>
    @Query("SELECT * FROM offline_files WHERE localId=:id") suspend fun files(id: String): List<OfflineFile>
    @Query("SELECT * FROM offline_files WHERE localId=:id AND videoId=:video") suspend fun file(id: String, video: String): OfflineFile?
    @Upsert suspend fun publish(file: OfflineFile)
    @Delete suspend fun remove(file: OfflineFile)
}
