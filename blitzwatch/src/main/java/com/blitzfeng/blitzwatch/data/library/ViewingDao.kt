package com.blitzfeng.blitzwatch.data.library

import androidx.room.*
import java.util.UUID
import kotlinx.coroutines.flow.Flow

internal const val RECENT = "recent"
internal enum class PlayIntent { PLAY, PAUSED, INTERRUPTED, FAILED, ENDED }
internal data class Origin(val playlistId: String, val epoch: Long, val filtered: Boolean) {
    val purpose get() = "playlist/$playlistId"
}

// 来源和轮序不可变。只在排列改变时换标识，进度检查点复用已有条目。
internal class Round(
    val source: String,
    val original: List<String>,
    val ids: List<String>,
    val shuffled: Boolean,
    val key: String = UUID.randomUUID().toString(),
    val origin: Origin? = null,
) {
    init {
        require(ids.isNotEmpty() && ids.size == original.size)
        require(ids.toSet().let { it.size == ids.size && it == original.toSet() })
    }
}

@Entity(
    tableName = "playback_progress", primaryKeys = ["localId", "purpose"],
    foreignKeys = [ForeignKey(Library::class, ["localId"], ["localId"])],
)
internal data class PlaybackPoint(
    val localId: String, val purpose: String, val roundId: String, val source: String, val shuffled: Boolean,
    val videoId: String, val sha256: String, val size: Long, val ordinal: Int, val total: Int,
    val pass: Long, val positionMs: Long, val intent: PlayIntent, val updatedMs: Long,
    @Embedded val origin: Origin? = null,
) {
    fun matches(asset: Asset?) = asset != null && asset.localId == localId && asset.videoId == videoId &&
        asset.role == "video" && asset.sha256 == sha256 && asset.size == size
}

@Entity(
    tableName = "playback_queue_items", primaryKeys = ["localId", "purpose", "ordinal"],
    foreignKeys = [ForeignKey(PlaybackPoint::class, ["localId", "purpose"], ["localId", "purpose"],
        onDelete = ForeignKey.CASCADE)],
)
internal data class QueueRow(
    val localId: String, val purpose: String, val ordinal: Int, val originalId: String, val videoId: String,
)

@Entity(
    tableName = "play_history", indices = [Index("localId", "entryId")],
    foreignKeys = [ForeignKey(Library::class, ["localId"], ["localId"])],
)
internal data class HistoryEntry(
    @PrimaryKey(autoGenerate = true) val entryId: Long = 0,
    val localId: String, val videoId: String, val watchedMs: Long, val positionMs: Long,
)

@Dao
internal interface ViewingDao {
    @Query("SELECT * FROM playback_progress WHERE localId=:id AND purpose=:purpose")
    fun observe(id: String, purpose: String = RECENT): Flow<PlaybackPoint?>

    @Query("""SELECT m.* FROM media_assets m JOIN videos v USING(localId, videoId)
        WHERE m.localId=:id AND m.videoId=:video AND m.role='video' AND v.available=0""")
    suspend fun removedAsset(id: String, video: String): Asset?

    @Query("SELECT * FROM playback_progress WHERE localId=:id AND purpose=:purpose")
    suspend fun point(id: String, purpose: String = RECENT): PlaybackPoint?

    @Query("SELECT * FROM playback_queue_items WHERE localId=:id AND purpose=:purpose ORDER BY ordinal")
    suspend fun rows(id: String, purpose: String): List<QueueRow>

    @Query("SELECT * FROM play_history WHERE localId=:id ORDER BY entryId DESC LIMIT 1")
    suspend fun last(id: String): HistoryEntry?

    @Query("SELECT * FROM play_history WHERE localId=:id ORDER BY watchedMs DESC, entryId DESC")
    fun history(id: String): Flow<List<HistoryEntry>>

    @Query("SELECT count(*) FROM watched_videos WHERE localId=:id")
    fun watchedCount(id: String): Flow<Int>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun mark(row: WatchedVideo): Long
    @Upsert suspend fun write(point: PlaybackPoint)
    @Insert suspend fun insert(rows: List<QueueRow>)
    @Insert suspend fun add(entry: HistoryEntry)
    @Update suspend fun update(entry: HistoryEntry)

    @Query("DELETE FROM playback_progress WHERE localId=:id AND purpose=:purpose")
    suspend fun drop(id: String, purpose: String)

    @Query("DELETE FROM playback_progress WHERE localId=:id")
    suspend fun clearProgress(id: String)

    @Query("DELETE FROM play_history WHERE localId=:id")
    suspend fun clearHistory(id: String)

    @Query("""
        SELECT v.videoId, a.name AS author, v.title AS description, v.publishedAtSec,
               c.path AS cover_path, c.sha256 AS cover_sha256, c.size AS cover_size
        FROM videos v JOIN authors a USING(localId, authorKey)
        JOIN media_assets m ON m.localId=v.localId AND m.videoId=v.videoId AND m.role='video'
        LEFT JOIN media_assets c ON c.localId=v.localId AND c.videoId=v.videoId AND c.role='cover'
        WHERE v.localId=:id AND v.videoId=:video AND v.available=1
    """)
    suspend fun card(id: String, video: String): HomeVideo?
}

internal suspend fun WatchDatabase.saveViewing(point: PlaybackPoint, round: Round, localCopy: Boolean = false, verified: Asset? = null) = withTransaction {
    val id = point.localId
    val dao = viewing()
    require(point.roundId == round.key && point.total == round.ids.size && round.ids[point.ordinal] == point.videoId)
    // P4 已验证副本实际出帧时，可按软失效前保留的同版摘要记进度。普通缓存没有这项资格。
    require(library().resources(id, point.videoId).any(point::matches) ||
        localCopy && (point.matches(verified) || point.matches(dao.removedAsset(id, point.videoId))))
    require(point.purpose == RECENT && point.origin == round.origin)
    suspend fun save(snapshot: PlaybackPoint) {
        val replace = dao.point(id, snapshot.purpose)?.roundId != round.key
        if (replace) dao.drop(id, snapshot.purpose)
        dao.write(snapshot)
        if (replace) dao.insert(round.ids.mapIndexed { i, video ->
            QueueRow(id, snapshot.purpose, i, round.original[i], video)
        })
    }
    save(point)
    // 家庭视频独立保留逐条进度。只写断点，不为每个视频复制整份队列。
    if (library().video(id, point.videoId)?.homeOrder != null) {
        dao.write(point.copy(purpose = "home/${point.videoId}"))
    }
    round.origin?.let { origin ->
        val lists = playlists()
        val row = lists.find(id, origin.playlistId)
        if (row?.activeName != null && row.epoch == origin.epoch && sync().position(id)?.isolated != true) {
            if (!row.recent) {
                lists.resetRecent(id)
                lists.markRecent(id, origin.playlistId)
            }
            if (!origin.filtered) save(point.copy(purpose = origin.purpose))
        }
    }
    val last = dao.last(id)
    if (last?.videoId == point.videoId) {
        dao.update(last.copy(watchedMs = point.updatedMs, positionMs = point.positionMs))
    } else {
        dao.add(HistoryEntry(localId = id, videoId = point.videoId,
            watchedMs = point.updatedMs, positionMs = point.positionMs))
        dao.mark(WatchedVideo(id, point.videoId))
    }
}

internal suspend fun WatchDatabase.round(point: PlaybackPoint): Round? = withTransaction {
    val dao = viewing()
    if (dao.point(point.localId, point.purpose) != point) return@withTransaction null
    val rows = dao.rows(point.localId, point.purpose)
    if (rows.size != point.total || rows.getOrNull(point.ordinal)?.videoId != point.videoId) return@withTransaction null
    Round(point.source, rows.map { it.originalId }, rows.map { it.videoId }, point.shuffled, point.roundId, point.origin)
}
