package com.blitzfeng.blitzwatch.data.library

import android.content.Context
import androidx.room.AutoMigration
import androidx.room.Database
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Room
import androidx.room.RoomDatabase
import com.blitzfeng.blitzwatch.data.connection.LibraryScope

internal data class Counts(
    val videos: Int,
    val authors: Int,
    val tags: Int,
    val links: Int,
    val assets: Int,
)

@Entity(tableName = "libraries", indices = [Index("site", "accountId", "libraryId", unique = true)])
internal data class Library(
    @PrimaryKey val localId: String,
    @Embedded val scope: LibraryScope,
    val sequence: Long,
    val versionId: String,
    val sha256: String,
    val bytes: Long,
    val successMs: Long,
    @Embedded val counts: Counts,
)

@Entity(
    tableName = "authors", primaryKeys = ["localId", "authorKey"],
    foreignKeys = [ForeignKey(Library::class, ["localId"], ["localId"])],
)
internal data class Author(val localId: String, val authorKey: String, val name: String)

@Entity(
    tableName = "tags", primaryKeys = ["localId", "tagKey"],
    foreignKeys = [ForeignKey(Library::class, ["localId"], ["localId"])],
)
internal data class Tag(val localId: String, val tagKey: String, val name: String)

@Entity(
    tableName = "videos", primaryKeys = ["localId", "videoId"],
    foreignKeys = [ForeignKey(Author::class, ["localId", "authorKey"], ["localId", "authorKey"])],
    indices = [
        Index("localId", "authorKey", "downloadedAtMs"),
        Index("localId", "available", "downloadedAtMs", "videoId"),
        Index("localId", "available", "publishedAtSec", "videoId"),
        Index("localId", "available", "diggCount", "videoId"),
    ],
)
internal data class Video(
    val localId: String,
    val videoId: String,
    val authorKey: String,
    val title: String,
    val summary: String?,
    val downloadedAtMs: Long?,
    val publishedAtSec: Long?,
    val diggCount: Long?,
    val liked: Boolean,
    val collected: Boolean,
    val cloudOnly: Boolean,
    val available: Boolean = true,
    val homeOrder: Int? = null,
)

@Entity(
    tableName = "video_tags", primaryKeys = ["localId", "videoId", "tagKey"],
    foreignKeys = [
        ForeignKey(Video::class, ["localId", "videoId"], ["localId", "videoId"]),
        ForeignKey(Tag::class, ["localId", "tagKey"], ["localId", "tagKey"]),
    ],
    indices = [Index("localId", "tagKey", "videoId")],
)
internal data class VideoTag(val localId: String, val videoId: String, val tagKey: String)

@Entity(
    tableName = "media_assets", primaryKeys = ["localId", "videoId", "role"],
    foreignKeys = [ForeignKey(Video::class, ["localId", "videoId"], ["localId", "videoId"])],
    indices = [Index("localId", "role", "sha256", "size")],
)
internal data class Asset(
    val localId: String,
    val videoId: String,
    val role: String,
    val path: String,
    val sha256: String,
    val size: Long,
)

// 仅由本机观看记录提供。与公开索引隔离，作品暂时失效或更新时不清除。
@Entity(
    tableName = "watched_videos", primaryKeys = ["localId", "videoId"],
    foreignKeys = [ForeignKey(Video::class, ["localId", "videoId"], ["localId", "videoId"])],
)
internal data class WatchedVideo(val localId: String, val videoId: String)

@Database(
    entities = [
        Library::class, Author::class, Tag::class, Video::class, VideoTag::class, Asset::class,
        WatchedVideo::class, PlaybackPoint::class, QueueRow::class, HistoryEntry::class,
        Playlist::class, QuickTarget::class, Membership::class, PendingEdit::class, EditArgument::class,
        SyncPosition::class, ConfirmedList::class, ConfirmedItem::class, Submission::class, SyncRecord::class,
        DownloadTask::class, OfflineFile::class, Exclusion::class,
    ],
    autoMigrations = [AutoMigration(from = 1, to = 2), AutoMigration(from = 2, to = 3), AutoMigration(from = 3, to = 4),
        AutoMigration(from = 4, to = 5), AutoMigration(from = 5, to = 6), AutoMigration(from = 6, to = 7),
        AutoMigration(from = 7, to = 8), AutoMigration(from = 8, to = 9)],
    version = 9, exportSchema = true,
)
internal abstract class WatchDatabase : RoomDatabase() {
    abstract fun library(): LibraryDao
    abstract fun viewing(): ViewingDao
    abstract fun offline(): OfflineDao
    abstract fun sync(): SyncDao
    abstract fun playlists(): PlaylistDao

    companion object {
        @Volatile private var instance: WatchDatabase? = null

        fun get(context: Context): WatchDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(context.applicationContext, WatchDatabase::class.java, "watch.db")
                .build().also { instance = it }
        }
    }
}
