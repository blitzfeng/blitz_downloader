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
    val publishedAtSec: Long?, val savedMs: Long? = null,
)

@Entity(tableName = "offline_exclusions", primaryKeys = ["localId", "videoId"])
internal data class Exclusion(val localId: String, val videoId: String)

internal fun Asset.sameVersion(other: Asset?) = other != null && localId == other.localId &&
    videoId == other.videoId && role == other.role && sha256 == other.sha256 && size == other.size

private const val AUTO = """SELECT DISTINCT i.videoId FROM playlist_items i JOIN playlists p USING(localId,playlistId)
    JOIN videos v USING(localId,videoId)
    WHERE i.localId=:id AND p.activeName IS NOT NULL AND p.autoOffline=1 AND i.ordinal IS NOT NULL
    AND NOT EXISTS (SELECT 1 FROM SyncPosition s WHERE s.localId=i.localId AND s.isolated=1)
    AND v.available=1 AND NOT EXISTS (SELECT 1 FROM offline_exclusions e WHERE e.localId=i.localId AND e.videoId=i.videoId)"""

@Dao
internal interface OfflineDao {
    @Query("""SELECT v.videoId, a.name AS author, v.title AS description, v.publishedAtSec,
        c.path AS cover_path, c.sha256 AS cover_sha256, c.size AS cover_size
        FROM videos v JOIN authors a USING(localId,authorKey)
        LEFT JOIN media_assets c ON c.localId=v.localId AND c.videoId=v.videoId AND c.role='cover'
        WHERE v.localId=:id AND v.videoId IN (:videos)""")
    suspend fun taskCards(id: String, videos: List<String>): List<HomeVideo>

    @Query("""SELECT f.videoId, f.title AS description, f.author, f.publishedAtSec,
        c.path AS cover_path, c.sha256 AS cover_sha256, c.size AS cover_size
        FROM offline_files f LEFT JOIN media_assets c ON c.localId=f.localId AND c.videoId=f.videoId AND c.role='cover'
        WHERE f.localId=:id ORDER BY f.savedMs DESC, f.videoId""")
    fun cards(id: String): kotlinx.coroutines.flow.Flow<List<HomeVideo>>

    @Query("""SELECT f.videoId, f.savedMs, w.videoId IS NOT NULL AS watched, max(h.watchedMs) AS lastMs
        FROM offline_files f LEFT JOIN watched_videos w USING(localId,videoId)
        LEFT JOIN play_history h USING(localId,videoId)
        WHERE f.localId=:id GROUP BY f.videoId""")
    suspend fun ages(id: String): List<CopyAge>

    @Query("""SELECT m.*, v.title, a.name AS author, c.path AS cover_path, c.sha256 AS cover_sha256, c.size AS cover_size
        FROM media_assets m JOIN videos v USING(localId,videoId) JOIN authors a USING(localId,authorKey)
        LEFT JOIN media_assets c ON c.localId=m.localId AND c.videoId=m.videoId AND c.role='cover'
        LEFT JOIN offline_files f ON f.localId=m.localId AND f.videoId=m.videoId
        LEFT JOIN download_tasks d ON d.localId=m.localId AND d.videoId=m.videoId AND d.status!='CANCELLED'
        WHERE m.localId=:id AND m.role='video' AND v.available=1 AND m.size>0 AND f.token IS NULL AND d.token IS NULL
        AND (:list IS NULL OR EXISTS(SELECT 1 FROM playlist_items i JOIN playlists p USING(localId,playlistId)
            WHERE i.localId=m.localId AND i.videoId=m.videoId AND p.activeName IS NOT NULL
            AND NOT EXISTS (SELECT 1 FROM SyncPosition s WHERE s.localId=i.localId AND s.isolated=1)
            AND i.playlistId=:list AND i.ordinal IS NOT NULL))
        ORDER BY v.downloadedAtMs DESC, m.videoId""")
    suspend fun choices(id: String, list: String?): List<DownloadChoice>

    @Upsert suspend fun enqueue(rows: List<DownloadTask>)
    @Query("DELETE FROM offline_exclusions WHERE localId=:id AND videoId IN (:videos)")
    suspend fun allowBatch(id: String, videos: List<String>)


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
